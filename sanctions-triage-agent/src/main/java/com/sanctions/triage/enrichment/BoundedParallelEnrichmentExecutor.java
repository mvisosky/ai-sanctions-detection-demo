package com.sanctions.triage.enrichment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.spi.CorporateRegistryPort;
import com.sanctions.domain.spi.MerchantContextLookupPort;
import com.sanctions.domain.spi.SanctionEntityLookupPort;
import com.sanctions.domain.triage.ToolExecutionRecord;
import com.sanctions.domain.triage.ToolExecutionStatus;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.StructuredTaskScope.Subtask;
import java.util.concurrent.ThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Concurrently executes all 4 read-only L1 enrichment tools on Java 25 Virtual Threads using
 * JEP 505 {@link StructuredTaskScope} with {@code Joiner.awaitAll()} (non-fail-fast) and a strict
 * hard wall-clock deadline (default 10 seconds).
 *
 * <p>Every tool produces an explicit {@link ToolExecutionRecord} ({@code OK}, {@code UNAVAILABLE},
 * {@code TIMEOUT}, or {@code ERROR}) in {@code toolLedger} so the LLM never guesses missing facts.
 */
@Component
public class BoundedParallelEnrichmentExecutor {

    public static final String TOOL_GET_SANCTION_ENTITY = "get_sanction_entity";
    public static final String TOOL_GET_MERCHANT_CONTEXT = "get_merchant_context";
    public static final String TOOL_LOOKUP_CORPORATE_REGISTRY = "lookup_corporate_registry";
    public static final String TOOL_CHECK_TRANSSHIPMENT_RISK = "check_transshipment_risk";

    public static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(10);

    private static final Logger log = LoggerFactory.getLogger(BoundedParallelEnrichmentExecutor.class);

    private final SanctionEntityLookupPort sanctionEntityLookupPort;
    private final MerchantContextLookupPort merchantContextLookupPort;
    private final CorporateRegistryPort corporateRegistryPort;
    private final TransshipmentRiskTool transshipmentRiskTool;
    private final ObjectMapper objectMapper;
    private final Duration deadline;

    @Autowired
    public BoundedParallelEnrichmentExecutor(
            ObjectProvider<SanctionEntityLookupPort> sanctionEntityLookupPortProvider,
            ObjectProvider<MerchantContextLookupPort> merchantContextLookupPortProvider,
            CorporateRegistryPort corporateRegistryPort,
            TransshipmentRiskTool transshipmentRiskTool,
            ObjectMapper objectMapper
    ) {
        this(
                sanctionEntityLookupPortProvider.getIfAvailable(),
                merchantContextLookupPortProvider.getIfAvailable(),
                corporateRegistryPort,
                transshipmentRiskTool,
                objectMapper,
                DEFAULT_DEADLINE
        );
    }

    public BoundedParallelEnrichmentExecutor(
            SanctionEntityLookupPort sanctionEntityLookupPort,
            MerchantContextLookupPort merchantContextLookupPort,
            CorporateRegistryPort corporateRegistryPort,
            TransshipmentRiskTool transshipmentRiskTool,
            ObjectMapper objectMapper,
            Duration deadline
    ) {
        this.sanctionEntityLookupPort = sanctionEntityLookupPort;
        this.merchantContextLookupPort = merchantContextLookupPort;
        this.corporateRegistryPort = corporateRegistryPort;
        this.transshipmentRiskTool = transshipmentRiskTool != null ? transshipmentRiskTool : new TransshipmentRiskTool();
        this.objectMapper = objectMapper;
        this.deadline = deadline != null && !deadline.isZero() && !deadline.isNegative() ? deadline : DEFAULT_DEADLINE;
    }

    public Duration deadline() {
        return deadline;
    }

    /**
     * Executes all 4 enrichment tools in parallel under a bounded JEP 505 {@link StructuredTaskScope}.
     */
    public List<ToolExecutionRecord> executeAll(ScreeningRequest request, ScreeningResult result) {
        long batchStartNanos = System.nanoTime();
        String sanctionCallId = "tc_sanction_entity_1";
        String merchantCallId = "tc_merchant_context_2";
        String registryCallId = "tc_corporate_registry_3";
        String transshipmentCallId = "tc_transshipment_risk_4";

        ThreadFactory virtualThreadFactory = Thread.ofVirtual()
                .name("triage-enrich-", 0)
                .factory();

        Subtask<ToolExecutionRecord> sanctionTask;
        Subtask<ToolExecutionRecord> merchantTask;
        Subtask<ToolExecutionRecord> registryTask;
        Subtask<ToolExecutionRecord> transshipmentTask;
        boolean scopeTimedOut = false;

        try (var scope = StructuredTaskScope.open(
                StructuredTaskScope.Joiner.<ToolExecutionRecord>awaitAll(),
                cf -> cf.withName("sanctions-parallel-enrichment")
                        .withThreadFactory(virtualThreadFactory)
                        .withTimeout(deadline)
        )) {
            sanctionTask = scope.fork(() -> executeGetSanctionEntity(sanctionCallId, result));
            merchantTask = scope.fork(() -> executeGetMerchantContext(merchantCallId, request));
            registryTask = scope.fork(() -> executeLookupCorporateRegistry(registryCallId, request));
            transshipmentTask = scope.fork(() -> executeCheckTransshipmentRisk(transshipmentCallId, request, result));

            try {
                scope.join();
            } catch (StructuredTaskScope.TimeoutException te) {
                scopeTimedOut = true;
                log.warn(
                        "Parallel enrichment hit {}ms hard deadline; collecting completed tools and marking unfinished tools as TIMEOUT",
                        deadline.toMillis()
                );
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                scopeTimedOut = true;
                log.warn("Parallel enrichment interrupted while waiting for tools");
            }
        }

        long totalElapsedMs = elapsedMs(batchStartNanos);
        return List.of(
                resolveSubtask(sanctionTask, sanctionCallId, TOOL_GET_SANCTION_ENTITY, scopeTimedOut, totalElapsedMs),
                resolveSubtask(merchantTask, merchantCallId, TOOL_GET_MERCHANT_CONTEXT, scopeTimedOut, totalElapsedMs),
                resolveSubtask(registryTask, registryCallId, TOOL_LOOKUP_CORPORATE_REGISTRY, scopeTimedOut, totalElapsedMs),
                resolveSubtask(transshipmentTask, transshipmentCallId, TOOL_CHECK_TRANSSHIPMENT_RISK, scopeTimedOut, totalElapsedMs)
        );
    }

    private ToolExecutionRecord resolveSubtask(
            Subtask<ToolExecutionRecord> subtask,
            String toolCallId,
            String toolName,
            boolean scopeTimedOut,
            long totalElapsedMs
    ) {
        return switch (subtask.state()) {
            case SUCCESS -> {
                ToolExecutionRecord record = subtask.get();
                yield record != null
                        ? record
                        : new ToolExecutionRecord(toolCallId, toolName, ToolExecutionStatus.UNAVAILABLE, totalElapsedMs, null, "Null tool result");
            }
            case UNAVAILABLE -> new ToolExecutionRecord(
                    toolCallId,
                    toolName,
                    ToolExecutionStatus.TIMEOUT,
                    totalElapsedMs,
                    null,
                    "Tool execution exceeded " + deadline.toMillis() + "ms deadline"
            );
            case FAILED -> {
                Throwable ex = subtask.exception();
                if (scopeTimedOut && isInterruptionCause(ex)) {
                    yield new ToolExecutionRecord(
                            toolCallId,
                            toolName,
                            ToolExecutionStatus.TIMEOUT,
                            totalElapsedMs,
                            null,
                            "Tool execution cancelled after exceeding " + deadline.toMillis() + "ms deadline"
                    );
                }
                yield new ToolExecutionRecord(
                        toolCallId,
                        toolName,
                        ToolExecutionStatus.ERROR,
                        totalElapsedMs,
                        null,
                        ex != null && ex.getMessage() != null ? ex.getMessage() : "Tool execution failed"
                );
            }
        };
    }

    private ToolExecutionRecord executeGetSanctionEntity(String toolCallId, ScreeningResult result) {
        long startNanos = System.nanoTime();
        try {
            CandidateMatch topCandidate = result != null ? result.topCandidate() : null;
            SanctionedEntityDocument doc = null;
            if (topCandidate != null && topCandidate.entity() != null) {
                String entityId = topCandidate.entity().entityId();
                if (sanctionEntityLookupPort != null && entityId != null && !entityId.isBlank()) {
                    Optional<SanctionedEntityDocument> fetched = sanctionEntityLookupPort.findByEntityId(entityId);
                    doc = fetched.orElse(topCandidate.entity());
                } else {
                    doc = topCandidate.entity();
                }
            }
            if (doc == null) {
                return new ToolExecutionRecord(
                        toolCallId,
                        TOOL_GET_SANCTION_ENTITY,
                        ToolExecutionStatus.UNAVAILABLE,
                        elapsedMs(startNanos),
                        null,
                        "No matched sanction entity available for lookup"
                );
            }

            // Explicitly strip weak_aliases so the LLM never observes or relies upon uncorroborated weak aliases.
            ObjectNode entityNode = objectMapper.valueToTree(doc);
            entityNode.remove("weak_aliases");
            entityNode.remove("weakAliases");

            String payloadJson = objectMapper.writeValueAsString(entityNode);
            return new ToolExecutionRecord(
                    toolCallId,
                    TOOL_GET_SANCTION_ENTITY,
                    ToolExecutionStatus.OK,
                    elapsedMs(startNanos),
                    payloadJson,
                    null
            );
        } catch (Exception e) {
            return handleToolException(toolCallId, TOOL_GET_SANCTION_ENTITY, startNanos, e);
        }
    }

    private ToolExecutionRecord executeGetMerchantContext(String toolCallId, ScreeningRequest request) {
        long startNanos = System.nanoTime();
        try {
            if (merchantContextLookupPort == null || request == null || request.merchantId() == null) {
                return new ToolExecutionRecord(
                        toolCallId,
                        TOOL_GET_MERCHANT_CONTEXT,
                        ToolExecutionStatus.UNAVAILABLE,
                        elapsedMs(startNanos),
                        null,
                        "Merchant context source unavailable"
                );
            }
            MerchantContextLookupPort.MerchantOrderContext context = merchantContextLookupPort.getMerchantContext(
                    request.merchantId(),
                    request.externalOrderId(),
                    request.email(),
                    request.checkoutIp()
            );
            if (context == null) {
                return new ToolExecutionRecord(
                        toolCallId,
                        TOOL_GET_MERCHANT_CONTEXT,
                        ToolExecutionStatus.UNAVAILABLE,
                        elapsedMs(startNanos),
                        null,
                        "No merchant context found for order"
                );
            }
            // Enforce strict tenant isolation before exposing payload to the LLM.
            if (context.merchantId() != null && !request.merchantId().equals(context.merchantId())) {
                return new ToolExecutionRecord(
                        toolCallId,
                        TOOL_GET_MERCHANT_CONTEXT,
                        ToolExecutionStatus.ERROR,
                        elapsedMs(startNanos),
                        null,
                        "Tenant isolation mismatch in merchant context payload"
                );
            }
            String payloadJson = objectMapper.writeValueAsString(context);
            return new ToolExecutionRecord(
                    toolCallId,
                    TOOL_GET_MERCHANT_CONTEXT,
                    ToolExecutionStatus.OK,
                    elapsedMs(startNanos),
                    payloadJson,
                    null
            );
        } catch (Exception e) {
            return handleToolException(toolCallId, TOOL_GET_MERCHANT_CONTEXT, startNanos, e);
        }
    }

    private ToolExecutionRecord executeLookupCorporateRegistry(String toolCallId, ScreeningRequest request) {
        long startNanos = System.nanoTime();
        try {
            if (corporateRegistryPort == null || request == null) {
                return new ToolExecutionRecord(
                        toolCallId,
                        TOOL_LOOKUP_CORPORATE_REGISTRY,
                        ToolExecutionStatus.UNAVAILABLE,
                        elapsedMs(startNanos),
                        null,
                        "Corporate registry port unavailable"
                );
            }
            String companyQuery = request.companyName() != null && !request.companyName().isBlank()
                    ? request.companyName()
                    : (request.hasCorporateIndicator() ? request.partyName() : null);
            if (companyQuery == null || companyQuery.isBlank()) {
                return new ToolExecutionRecord(
                        toolCallId,
                        TOOL_LOOKUP_CORPORATE_REGISTRY,
                        ToolExecutionStatus.UNAVAILABLE,
                        elapsedMs(startNanos),
                        null,
                        "No corporate entity name present on order for registry lookup"
                );
            }
            String countryCode = request.shippingCountry() != null && !request.shippingCountry().isBlank()
                    ? request.shippingCountry()
                    : request.billingCountry();

            Optional<CorporateRegistryPort.CorporateRegistryRecord> record =
                    corporateRegistryPort.lookupCompany(companyQuery, countryCode);
            if (record.isEmpty()) {
                return new ToolExecutionRecord(
                        toolCallId,
                        TOOL_LOOKUP_CORPORATE_REGISTRY,
                        ToolExecutionStatus.UNAVAILABLE,
                        elapsedMs(startNanos),
                        null,
                        "Corporate registry returned no matching record"
                );
            }
            String payloadJson = objectMapper.writeValueAsString(record.get());
            return new ToolExecutionRecord(
                    toolCallId,
                    TOOL_LOOKUP_CORPORATE_REGISTRY,
                    ToolExecutionStatus.OK,
                    elapsedMs(startNanos),
                    payloadJson,
                    null
            );
        } catch (Exception e) {
            return handleToolException(toolCallId, TOOL_LOOKUP_CORPORATE_REGISTRY, startNanos, e);
        }
    }

    private ToolExecutionRecord executeCheckTransshipmentRisk(
            String toolCallId,
            ScreeningRequest request,
            ScreeningResult result
    ) {
        long startNanos = System.nanoTime();
        try {
            TransshipmentRiskTool.TransshipmentRiskAssessment assessment =
                    transshipmentRiskTool.assess(request, result);
            String payloadJson = objectMapper.writeValueAsString(assessment);
            return new ToolExecutionRecord(
                    toolCallId,
                    TOOL_CHECK_TRANSSHIPMENT_RISK,
                    ToolExecutionStatus.OK,
                    elapsedMs(startNanos),
                    payloadJson,
                    null
            );
        } catch (JsonProcessingException e) {
            return new ToolExecutionRecord(
                    toolCallId,
                    TOOL_CHECK_TRANSSHIPMENT_RISK,
                    ToolExecutionStatus.ERROR,
                    elapsedMs(startNanos),
                    null,
                    "Failed to serialize transshipment risk assessment: " + e.getMessage()
            );
        } catch (Exception e) {
            return handleToolException(toolCallId, TOOL_CHECK_TRANSSHIPMENT_RISK, startNanos, e);
        }
    }

    private ToolExecutionRecord handleToolException(String toolCallId, String toolName, long startNanos, Exception e) {
        if (Thread.currentThread().isInterrupted() || isInterruptionCause(e)) {
            return new ToolExecutionRecord(
                    toolCallId,
                    toolName,
                    ToolExecutionStatus.TIMEOUT,
                    elapsedMs(startNanos),
                    null,
                    "Tool execution interrupted/timed out after " + elapsedMs(startNanos) + "ms"
            );
        }
        return new ToolExecutionRecord(
                toolCallId,
                toolName,
                ToolExecutionStatus.ERROR,
                elapsedMs(startNanos),
                null,
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
        );
    }

    private static boolean isInterruptionCause(Throwable t) {
        Throwable cursor = t;
        while (cursor != null) {
            if (cursor instanceof InterruptedException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
