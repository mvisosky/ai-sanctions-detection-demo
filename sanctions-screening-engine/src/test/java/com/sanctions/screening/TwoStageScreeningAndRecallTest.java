package com.sanctions.screening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.compliance.WhitelistEntry;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ProgramTier;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import com.sanctions.domain.spi.WhitelistPort;
import com.sanctions.screening.geo.LocalMaxMindIpGeoAdapter;
import com.sanctions.screening.geo.SanctionedTerritoryEvaluator;
import com.sanctions.screening.recall.CandidateRecallPort;
import com.sanctions.screening.recall.OpenSearchRecallClient;
import com.sanctions.screening.scoring.DeterministicScoringEngine;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.query_dsl.BoolQuery;
import org.opensearch.client.opensearch._types.query_dsl.MultiMatchQuery;
import org.opensearch.client.opensearch._types.query_dsl.TextQueryType;
import org.opensearch.client.opensearch.core.SearchRequest;

class TwoStageScreeningAndRecallTest {

    @Test
    void openSearchRecallClientBuildsExactStage1QueryContract() {
        OpenSearchClient mockClient = mock(OpenSearchClient.class);
        OpenSearchRecallClient recallClient = new OpenSearchRecallClient(mockClient, "sanctions_entities_live");

        ScreeningRequest request = new ScreeningRequest(
                UUID.randomUUID(),
                ConnectorType.SHOPIFY,
                "ORD-100",
                "FO-100",
                "Viktor Bout",
                null,
                EntitySchemaType.PERSON,
                "AE",
                "Dubai",
                "Dubai",
                null,
                "AE",
                null,
                "buyer@example.com",
                "1967-01-13",
                1967,
                List.of("RU-9911-2233"),
                new BigDecimal("1500.00"),
                null,
                List.of()
        );

        SearchRequest searchRequest = recallClient.buildRecallSearchRequest(request);

        assertThat(searchRequest.index()).containsExactly("sanctions_entities_live");
        assertThat(searchRequest.size()).isEqualTo(75);

        BoolQuery bool = searchRequest.query().bool();
        assertThat(bool.filter()).hasSize(1);
        assertThat(bool.filter().getFirst().term().field()).isEqualTo("active_sanction");
        assertThat(bool.filter().getFirst().term().value().booleanValue()).isTrue();

        assertThat(bool.must()).hasSize(1);
        MultiMatchQuery mm = bool.must().getFirst().multiMatch();
        assertThat(mm.type()).isEqualTo(TextQueryType.BestFields);
        assertThat(mm.minimumShouldMatch()).isEqualTo("75%");
        assertThat(mm.fields()).containsExactly(
                "strong_names^4.0",
                "strong_names.phonetic^2.0",
                "strong_names.ngram^1.0"
        );

        assertThat(bool.should()).hasSize(3);
        assertThat(bool.should().get(0).terms().field()).isEqualTo("countries");
        assertThat(bool.should().get(0).terms().boost()).isEqualTo(1.5f);
        assertThat(bool.should().get(1).terms().field()).isEqualTo("birth_years");
        assertThat(bool.should().get(1).terms().boost()).isEqualTo(2.0f);
        assertThat(bool.should().get(2).terms().field()).isEqualTo("id_numbers");
        assertThat(bool.should().get(2).terms().boost()).isEqualTo(10.0f);
    }

    @Test
    void stage0ShortCircuitsSanctionedTerritoryWithoutCallingStage1Recall() {
        SanctionedTerritoryEvaluator territoryEvaluator = new SanctionedTerritoryEvaluator(
                LocalMaxMindIpGeoAdapter.offlineWithOverrides(Map.of()));
        CandidateRecallPort mockRecall = mock(CandidateRecallPort.class);
        DeterministicScoringEngine scoringEngine = new DeterministicScoringEngine();

        TwoStageScreeningService service = new TwoStageScreeningService(
                territoryEvaluator, mockRecall, scoringEngine, null);

        ScreeningRequest iranRequest = new ScreeningRequest(
                UUID.randomUUID(), ConnectorType.SHOPIFY, "ORD-IR", "FO-IR",
                "Ali Reza", null, EntitySchemaType.PERSON,
                "IR", "Tehran", "Tehran", null, "IR", null, "ali@example.ir",
                null, null, List.of(), new BigDecimal("250.00"), null, List.of());

        ScreeningResult result = service.screen(iranRequest);

        assertThat(result.status()).isEqualTo(ScreeningStatus.HELD_SANCTIONED_TERRITORY);
        assertThat(result.sanctionedTerritoryHit()).isTrue();
        assertThat(result.transshipmentRiskLevel()).isEqualTo(TransshipmentRiskLevel.HIGH);
        assertThat(result.topScore()).isEqualTo(1.00);
        verify(mockRecall, never()).recallCandidates(any());
    }

    @Test
    void twoStageServiceHoldsOnHighScoreAndHonorsValidWhitelist() {
        UUID merchantId = UUID.randomUUID();
        SanctionedEntityDocument sanctioned = new SanctionedEntityDocument(
                "os-ent-99",
                "os-ent-99",
                "hash-99",
                EntitySchemaType.PERSON,
                ProgramTier.TIER_1_STRICT,
                true,
                List.of("Viktor Bout"),
                List.of(),
                List.of(),
                List.of("RU"),
                List.of("1967-01-13"),
                List.of(1967),
                List.of(),
                List.of("SDGT")
        );

        SanctionedTerritoryEvaluator territoryEvaluator = new SanctionedTerritoryEvaluator(
                LocalMaxMindIpGeoAdapter.offlineWithOverrides(Map.of()));
        CandidateRecallPort stubRecall = req -> List.of(sanctioned);
        DeterministicScoringEngine scoringEngine = new DeterministicScoringEngine();
        WhitelistPort mockWhitelist = mock(WhitelistPort.class);

        ScreeningRequest request = new ScreeningRequest(
                merchantId, ConnectorType.SHOPIFY, "ORD-200", "FO-200",
                "Viktor Bout", null, EntitySchemaType.PERSON,
                "AE", "Dubai", "Dubai", null, "AE", null, "viktor@example.com",
                null, 1967, List.of(), new BigDecimal("5000.00"), null, List.of());

        when(mockWhitelist.findValidEntry(any(), any(), any())).thenReturn(Optional.empty());

        TwoStageScreeningService service = new TwoStageScreeningService(
                territoryEvaluator, stubRecall, scoringEngine, mockWhitelist);

        ScreeningResult held = service.screen(
                request, MerchantPolicyConfig.safeDefaults(merchantId), "os-2026-12-10T1200Z-abc123");

        assertThat(held.status()).isEqualTo(ScreeningStatus.HELD_FOR_REVIEW);
        assertThat(held.datasetVersionId()).isEqualTo("os-2026-12-10T1200Z-abc123");
        assertThat(held.topScore()).isGreaterThanOrEqualTo(0.88);
        assertThat(held.transshipmentRiskLevel()).isEqualTo(TransshipmentRiskLevel.HIGH);
        assertThat(held.stage1LatencyMs()).isGreaterThanOrEqualTo(0L);
        assertThat(held.stage2LatencyMs()).isGreaterThanOrEqualTo(0L);

        // Now mark as whitelisted
        String expectedFp = TwoStageScreeningService.computePartyFingerprintHash(request);
        WhitelistEntry activeWhitelist = new WhitelistEntry(
                UUID.randomUUID(), merchantId, expectedFp, "os-ent-99",
                "os-2026-12-10T1200Z-abc123", UUID.randomUUID(), Instant.now(), null, null);
        when(mockWhitelist.findValidEntry(merchantId, expectedFp, "os-ent-99"))
                .thenReturn(Optional.of(activeWhitelist));

        ScreeningResult whitelisted = service.screen(
                request, MerchantPolicyConfig.safeDefaults(merchantId), "os-2026-12-10T1200Z-abc123");

        assertThat(whitelisted.status()).isEqualTo(ScreeningStatus.WHITELISTED);
    }
}
