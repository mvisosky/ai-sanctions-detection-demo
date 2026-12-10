package com.sanctions.triage.enrichment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ProgramTier;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import com.sanctions.domain.spi.MerchantContextLookupPort;
import com.sanctions.domain.spi.SanctionEntityLookupPort;
import com.sanctions.domain.triage.ToolExecutionRecord;
import com.sanctions.domain.triage.ToolExecutionStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Verifies Java 25 Virtual Threads + JEP 505 {@code StructuredTaskScope} bounded non-fail-fast
 * parallel enrichment: a hung tool times out cleanly as {@code TIMEOUT} while healthy sibling tools
 * still return {@code OK}, {@code weak_aliases} is stripped from {@code get_sanction_entity}, and
 * tenant isolation mismatches fail closed.
 */
class ParallelEnrichmentTimeoutTest {

    private static final UUID MERCHANT_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    void hungCorporateRegistryTimesOutCleanlyWhileHealthySiblingsReturnOk() {
        StubCorporateRegistryAdapter hungRegistry = new StubCorporateRegistryAdapter();
        hungRegistry.setSimulatedDelay(Duration.ofSeconds(5));

        SanctionedEntityDocument entity = sampleEntityWithWeakAliases();
        SanctionEntityLookupPort sanctionLookup = id -> Optional.of(entity);
        MerchantContextLookupPort merchantLookup = (merchantId, orderId, email, ip) ->
                new MerchantContextLookupPort.MerchantOrderContext(
                        merchantId, orderId, 4, 365, "US", "DE", "acme.example", 2400, 0
                );

        BoundedParallelEnrichmentExecutor executor = new BoundedParallelEnrichmentExecutor(
                sanctionLookup,
                merchantLookup,
                hungRegistry,
                new TransshipmentRiskTool(),
                OBJECT_MAPPER,
                Duration.ofMillis(400)
        );

        long startNanos = System.nanoTime();
        List<ToolExecutionRecord> ledger = executor.executeAll(sampleRequest(), sampleResult(entity));
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        // Proves the 5-second hung tool did not stall the scope past the 400ms deadline
        assertThat(elapsedMs).isLessThan(2_500L);
        assertThat(ledger).hasSize(4);

        Map<String, ToolExecutionRecord> byName = ledger.stream()
                .collect(Collectors.toMap(ToolExecutionRecord::toolName, Function.identity()));

        ToolExecutionRecord sanctionRecord = byName.get(BoundedParallelEnrichmentExecutor.TOOL_GET_SANCTION_ENTITY);
        assertThat(sanctionRecord.status()).isEqualTo(ToolExecutionStatus.OK);
        assertThat(sanctionRecord.payloadJson())
                .contains("Acme Industrial")
                .doesNotContain("weak_aliases")
                .doesNotContain("weakAliases")
                .doesNotContain("SecretWeakAlias");

        assertThat(byName.get(BoundedParallelEnrichmentExecutor.TOOL_GET_MERCHANT_CONTEXT).status())
                .isEqualTo(ToolExecutionStatus.OK);
        assertThat(byName.get(BoundedParallelEnrichmentExecutor.TOOL_CHECK_TRANSSHIPMENT_RISK).status())
                .isEqualTo(ToolExecutionStatus.OK);

        ToolExecutionRecord registryRecord = byName.get(BoundedParallelEnrichmentExecutor.TOOL_LOOKUP_CORPORATE_REGISTRY);
        assertThat(registryRecord.status()).isIn(ToolExecutionStatus.TIMEOUT, ToolExecutionStatus.UNAVAILABLE);
        assertThat(registryRecord.payloadJson()).isNull();
    }

    @Test
    void corporateRegistryFailureIsolatedWhileHealthySiblingsReturnOk() {
        StubCorporateRegistryAdapter failingRegistry = new StubCorporateRegistryAdapter();
        failingRegistry.setSimulateFailure(true, "Upstream registry HTTP 503");

        SanctionedEntityDocument entity = sampleEntityWithWeakAliases();
        MerchantContextLookupPort merchantLookup = (merchantId, orderId, email, ip) ->
                new MerchantContextLookupPort.MerchantOrderContext(
                        merchantId, orderId, 2, 120, "US", "DE", "acme.example", 2400, 0
                );

        BoundedParallelEnrichmentExecutor executor = new BoundedParallelEnrichmentExecutor(
                id -> Optional.of(entity),
                merchantLookup,
                failingRegistry,
                new TransshipmentRiskTool(),
                OBJECT_MAPPER,
                Duration.ofSeconds(2)
        );

        List<ToolExecutionRecord> ledger = executor.executeAll(sampleRequest(), sampleResult(entity));
        Map<String, ToolExecutionRecord> byName = ledger.stream()
                .collect(Collectors.toMap(ToolExecutionRecord::toolName, Function.identity()));

        assertThat(byName.get(BoundedParallelEnrichmentExecutor.TOOL_GET_SANCTION_ENTITY).status())
                .isEqualTo(ToolExecutionStatus.OK);
        assertThat(byName.get(BoundedParallelEnrichmentExecutor.TOOL_GET_MERCHANT_CONTEXT).status())
                .isEqualTo(ToolExecutionStatus.OK);
        assertThat(byName.get(BoundedParallelEnrichmentExecutor.TOOL_CHECK_TRANSSHIPMENT_RISK).status())
                .isEqualTo(ToolExecutionStatus.OK);

        ToolExecutionRecord registryRecord = byName.get(BoundedParallelEnrichmentExecutor.TOOL_LOOKUP_CORPORATE_REGISTRY);
        assertThat(registryRecord.status()).isEqualTo(ToolExecutionStatus.ERROR);
        assertThat(registryRecord.errorMessage()).contains("HTTP 503");
        assertThat(registryRecord.payloadJson()).isNull();
    }

    @Test
    void merchantContextTenantIsolationMismatchFailsClosedAsError() {
        UUID foreignTenantId = UUID.fromString("99999999-9999-9999-9999-999999999999");
        SanctionedEntityDocument entity = sampleEntityWithWeakAliases();
        MerchantContextLookupPort leakingPort = (merchantId, orderId, email, ip) ->
                new MerchantContextLookupPort.MerchantOrderContext(
                        foreignTenantId, orderId, 99, 1000, "US", "NY", "leaked.com", 5000, 0
                );

        BoundedParallelEnrichmentExecutor executor = new BoundedParallelEnrichmentExecutor(
                id -> Optional.of(entity),
                leakingPort,
                new StubCorporateRegistryAdapter(),
                new TransshipmentRiskTool(),
                OBJECT_MAPPER,
                Duration.ofSeconds(2)
        );

        List<ToolExecutionRecord> ledger = executor.executeAll(sampleRequest(), sampleResult(entity));
        ToolExecutionRecord merchantRecord = ledger.stream()
                .filter(r -> BoundedParallelEnrichmentExecutor.TOOL_GET_MERCHANT_CONTEXT.equals(r.toolName()))
                .findFirst()
                .orElseThrow();

        assertThat(merchantRecord.status()).isEqualTo(ToolExecutionStatus.ERROR);
        assertThat(merchantRecord.payloadJson()).isNull();
        assertThat(merchantRecord.errorMessage()).contains("Tenant isolation");
    }

    private static SanctionedEntityDocument sampleEntityWithWeakAliases() {
        return new SanctionedEntityDocument(
                "NK-COMP-77",
                "NK-CANON-77",
                "hash-77",
                EntitySchemaType.COMPANY,
                ProgramTier.TIER_2_STANDARD,
                true,
                List.of("Acme Industrial"),
                List.of("SecretWeakAlias", "AIS"),
                List.of("LLC"),
                List.of("RU"),
                List.of(),
                List.of(),
                List.of("RU-778899"),
                List.of("EU-FSL")
        );
    }

    private static ScreeningRequest sampleRequest() {
        return new ScreeningRequest(
                MERCHANT_ID,
                ConnectorType.SHOPIFY,
                "ORD-77",
                "gid://shopify/FulfillmentOrder/77",
                "Acme Industrial Supply",
                "Acme Industrial Supply LLC",
                EntitySchemaType.COMPANY,
                "US",
                "DE",
                "Wilmington",
                "19801",
                "US",
                "198.51.100.20",
                "ops@acme.example",
                null,
                null,
                List.of(),
                new BigDecimal("600.00"),
                null,
                List.of("CNC Bearing Assembly")
        );
    }

    private static ScreeningResult sampleResult(SanctionedEntityDocument entity) {
        CandidateMatch match = new CandidateMatch(
                entity, 0.90, 0.90, 0.92, 0.89, 0.85, false, false, "Acme Industrial", List.of()
        );
        return new ScreeningResult(
                UUID.randomUUID(),
                "os-2026-12-10T1200Z-abc123",
                ScreeningStatus.HELD_FOR_REVIEW,
                0.90,
                match,
                List.of(match),
                false,
                null,
                TransshipmentRiskLevel.LOW,
                10L,
                3L,
                Instant.now()
        );
    }
}
