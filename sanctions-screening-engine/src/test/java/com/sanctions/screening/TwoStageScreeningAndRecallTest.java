package com.sanctions.screening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.compliance.WhitelistEntry;
import com.sanctions.domain.screening.CandidateMatch;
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
import com.sanctions.screening.recall.RecalledCandidate;
import com.sanctions.screening.scoring.DeterministicScoringEngine;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.query_dsl.BoolQuery;
import org.opensearch.client.opensearch._types.query_dsl.MultiMatchQuery;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch._types.query_dsl.TextQueryType;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.search.Hit;
import org.opensearch.client.opensearch.core.search.HitsMetadata;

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

        // The single mandatory clause is "any of the name clauses"; the first is the original multi_match.
        assertThat(bool.must()).hasSize(1);
        BoolQuery nameClauses = bool.must().getFirst().bool();
        assertThat(nameClauses.minimumShouldMatch()).isEqualTo("1");
        MultiMatchQuery mm = nameClauses.should().getFirst().multiMatch();
        assertThat(mm.query()).isEqualTo("Viktor Bout");
        assertThat(mm.type()).isEqualTo(TextQueryType.BestFields);
        assertThat(mm.minimumShouldMatch()).isEqualTo("75%");
        assertThat(mm.fields()).containsExactly(
                "strong_names^4.0",
                "strong_names.phonetic^2.0",
                "strong_names.ngram^1.0"
        );

        // Derived clauses: romanization variants, name keys, phonetic keys, n-gram typo tolerance.
        assertThat(nameClauses.should()).anyMatch(q -> q.isMultiMatch()
                && q.multiMatch().fields().equals(List.of("name_variants^4.0"))
                && "75%".equals(q.multiMatch().minimumShouldMatch()));
        assertThat(nameClauses.should()).anyMatch(q -> q.isBool()
                && "75%".equals(q.bool().minimumShouldMatch())
                && q.bool().should().stream().allMatch(g -> g.isTerms() && g.terms().field().equals("name_keys")));
        assertThat(nameClauses.should()).anyMatch(q -> q.isBool()
                && "100%".equals(q.bool().minimumShouldMatch())
                && termFields(q).contains("name_phonetic_keys"));
        assertThat(nameClauses.should()).anyMatch(q -> q.isMatch()
                && q.match().field().equals("strong_names.ngram")
                && "40%".equals(q.match().minimumShouldMatch()));

        // Soft boosters are unchanged and stay optional.
        assertThat(bool.should()).hasSize(3);
        assertThat(bool.should().get(0).terms().field()).isEqualTo("countries");
        assertThat(bool.should().get(0).terms().boost()).isEqualTo(1.5f);
        assertThat(bool.should().get(1).terms().field()).isEqualTo("birth_years");
        assertThat(bool.should().get(1).terms().boost()).isEqualTo(2.0f);
        assertThat(bool.should().get(2).terms().field()).isEqualTo("id_numbers");
        assertThat(bool.should().get(2).terms().boost()).isEqualTo(10.0f);

        // Search-only derived fields are not read back; name_variants is, because Stage 2 scores it.
        assertThat(searchRequest.source().filter().excludes())
                .containsExactlyInAnyOrder("name_keys", "name_phonetic_keys", "name_ruleset", "name_vectors");
    }

    @Test
    void recallFallsBackToTheOriginalClauseWhenTheIndexPredatesTheRuleset() {
        OpenSearchRecallClient recallClient = new OpenSearchRecallClient(
                mock(OpenSearchClient.class), "sanctions_entities_live");

        SearchRequest searchRequest = recallClient.buildRecallSearchRequest(
                personRequest("Viktor Bout", null, EntitySchemaType.PERSON), false);

        BoolQuery bool = searchRequest.query().bool();
        assertThat(bool.must()).hasSize(1);
        MultiMatchQuery mm = bool.must().getFirst().multiMatch();
        assertThat(mm.minimumShouldMatch()).isEqualTo("75%");
        assertThat(mm.fields()).containsExactly(
                "strong_names^4.0", "strong_names.phonetic^2.0", "strong_names.ngram^1.0");
        assertThat(searchRequest.size()).isEqualTo(75);
    }

    @Test
    void recallQueryExpandsNicknamesSynonymsAndSoundAlikesButNeverTitlesOrLegalForms() {
        OpenSearchRecallClient recallClient = new OpenSearchRecallClient(
                mock(OpenSearchClient.class), "sanctions_entities_live");

        List<String> nicknameKeys = allTermValues(recallClient.buildRecallSearchRequest(
                personRequest("Billy Clinton", null, EntitySchemaType.PERSON)));
        assertThat(nicknameKeys).contains("n:william", "v:klinton");

        // A company name is read as an organisation only, so its legal form yields no key.
        List<String> companyKeys = allTermValues(recallClient.buildRecallSearchRequest(
                personRequest(null, "Eagles Pharma Inc", EntitySchemaType.COMPANY)));
        assertThat(companyKeys)
                .contains("s:eagle", "c:PHARMA")
                .noneMatch(k -> k.endsWith(":inc") || k.endsWith(":ink"));

        List<String> soundKeys = allTermValues(recallClient.buildRecallSearchRequest(
                personRequest("Heyzeus Garcia", null, EntitySchemaType.PERSON)));
        assertThat(soundKeys).contains("dm:HSS");

        // A Cyrillic name is searched under its list-style romanization as well as the generic one.
        SearchRequest cyrillic = recallClient.buildRecallSearchRequest(
                personRequest("Юрий Чайка", null, EntitySchemaType.PERSON));
        assertThat(cyrillic.query().bool().must().getFirst().bool().should())
                .anyMatch(q -> q.isMultiMatch() && q.multiMatch().query().equals("Yuriy Chayka")
                        && q.multiMatch().fields().contains("name_variants^4.0"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void recallSplitsHitsIntoTheDomainDocumentAndItsDerivedNameVariants() throws Exception {
        OpenSearchClient mockClient = mock(OpenSearchClient.class);
        ObjectNode source = new ObjectMapper().createObjectNode();
        source.put("entity_id", "os-ru-1");
        source.put("canonical_id", "os-ru-1");
        source.put("content_hash", "hash");
        source.put("schema_type", "PERSON");
        source.put("program_tier", "TIER_2_STANDARD");
        source.put("active_sanction", true);
        source.putArray("strong_names").add("Urij Cajka");
        source.putArray("weak_aliases").add("The Prosecutor");
        source.putArray("name_variants").add("Yuriy Chayka");
        // Search-only fields are excluded by the request, but a hit carrying them must still parse.
        source.putArray("name_keys").add("v:iuri");
        source.put("name_ruleset", "nm-test");

        SearchResponse<ObjectNode> response = mock(SearchResponse.class);
        HitsMetadata<ObjectNode> hits = mock(HitsMetadata.class);
        when(response.hits()).thenReturn(hits);
        when(hits.hits()).thenReturn(List.of(Hit.of(h -> h.index("sanctions_entities_live").id("os-ru-1").source(source))));
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class))).thenReturn(response);

        OpenSearchRecallClient recallClient = new OpenSearchRecallClient(mockClient, "sanctions_entities_live");
        List<RecalledCandidate> recalled = recallClient.recallWithSignals(
                personRequest("Yuri Chaika", null, EntitySchemaType.PERSON));

        assertThat(recalled).hasSize(1);
        RecalledCandidate candidate = recalled.getFirst();
        assertThat(candidate.entity().entityId()).isEqualTo("os-ru-1");
        assertThat(candidate.entity().strongNames()).containsExactly("Urij Cajka");
        assertThat(candidate.entity().weakAliases()).containsExactly("The Prosecutor");
        assertThat(candidate.nameVariants()).containsExactly("Yuriy Chayka");
        assertThat(candidate.semanticSimilarity()).isNull();

        // Scored end to end: the generic romanization alone would miss, the derived variant matches.
        CandidateMatch match = new DeterministicScoringEngine().score(
                personRequest("Yuri Chaika", null, EntitySchemaType.PERSON), candidate, null);
        assertThat(match.nameSimilarity()).isGreaterThanOrEqualTo(0.95);
        assertThat(match.matchedAlias()).isEqualTo("Yuriy Chayka");
    }

    private static List<String> termFields(Query query) {
        List<String> fields = new ArrayList<>();
        collectTerms(query, (field, value) -> fields.add(field));
        return fields;
    }

    private static List<String> allTermValues(SearchRequest searchRequest) {
        List<String> values = new ArrayList<>();
        for (Query clause : searchRequest.query().bool().must()) {
            collectTerms(clause, (field, value) -> {
                if (field.equals("name_keys") || field.equals("name_phonetic_keys")) {
                    values.add(value);
                }
            });
        }
        return values;
    }

    private static void collectTerms(Query query, BiConsumer<String, String> sink) {
        if (query.isBool()) {
            query.bool().should().forEach(q -> collectTerms(q, sink));
            query.bool().must().forEach(q -> collectTerms(q, sink));
        } else if (query.isTerms()) {
            query.terms().terms().value().forEach(v -> sink.accept(query.terms().field(), v.stringValue()));
        } else if (query.isTerm()) {
            sink.accept(query.term().field(), query.term().value().stringValue());
        }
    }

    private static ScreeningRequest personRequest(String partyName, String companyName, EntitySchemaType hint) {
        return new ScreeningRequest(
                UUID.randomUUID(), ConnectorType.DIRECT_API, "ORD-K", "FO-K",
                partyName, companyName, hint,
                null, null, null, null, null, null, "buyer@example.com",
                null, null, List.of(), new BigDecimal("100.00"), null, List.of());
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
