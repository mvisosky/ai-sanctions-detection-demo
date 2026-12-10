package com.sanctions.etl.opensearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.etl.opensearch.DeltaWhitelistInvalidator.InvalidationResult;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService.CanaryQuery;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService.CanaryVerificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.search.HitsMetadata;
import org.opensearch.client.opensearch.core.search.TotalHits;
import org.opensearch.client.opensearch.core.search.TotalHitsRelation;
import org.opensearch.client.opensearch.indices.OpenSearchIndicesClient;
import org.opensearch.client.opensearch.indices.UpdateAliasesRequest;

class OpenSearchSchemaAndLifecycleTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void schemaFactoryProducesStrictMappingAndExpectedAnalyzers() throws Exception {
        OpenSearchIndexSchemaFactory factory = new OpenSearchIndexSchemaFactory(objectMapper);
        String indexName = factory.physicalIndexName("os-2026-12-10T1200Z-a1b2c3");
        assertThat(indexName).isEqualTo("sanctions_entities_os-2026-12-10t1200z-a1b2c3");

        String json = factory.buildIndexSchemaJson(2);
        JsonNode root = objectMapper.readTree(json);

        JsonNode idxSettings = root.path("settings").path("index");
        assertThat(idxSettings.path("refresh_interval").asText()).isEqualTo("-1");
        assertThat(idxSettings.path("number_of_replicas").asInt()).isEqualTo(0);
        assertThat(idxSettings.path("number_of_shards").asInt()).isEqualTo(2);

        JsonNode analyzers = idxSettings.path("analysis").path("analyzer");
        assertThat(analyzers.has("name_exact_analyzer")).isTrue();
        assertThat(analyzers.has("name_phonetic_analyzer")).isTrue();
        assertThat(analyzers.has("name_ngram_analyzer")).isTrue();

        JsonNode mappings = root.path("mappings");
        assertThat(mappings.path("dynamic").asText()).isEqualTo("strict");

        JsonNode strongNames = mappings.path("properties").path("strong_names");
        assertThat(strongNames.path("analyzer").asText()).isEqualTo("name_exact_analyzer");
        assertThat(strongNames.path("fields").path("phonetic").path("analyzer").asText())
                .isEqualTo("name_phonetic_analyzer");
        assertThat(strongNames.path("fields").path("ngram").path("analyzer").asText())
                .isEqualTo("name_ngram_analyzer");
        assertThat(strongNames.path("fields").path("ngram").path("search_analyzer").asText())
                .isEqualTo("name_exact_analyzer");
        assertThat(strongNames.path("fields").path("keyword").path("type").asText()).isEqualTo("keyword");

        JsonNode weakAliases = mappings.path("properties").path("weak_aliases");
        assertThat(weakAliases.path("index").asBoolean()).isFalse();
    }

    @Test
    void deltaWhitelistInvalidatorOnlyInvalidatesModifiedAndRemovedCanonicalIds() {
        DeltaWhitelistInvalidator invalidator = new DeltaWhitelistInvalidator();

        Map<String, String> previous = Map.of(
                "cid-unchanged", "hash-aaa",
                "cid-modified", "hash-bbb-v1",
                "cid-removed", "hash-ccc"
        );
        Map<String, String> next = Map.of(
                "cid-unchanged", "hash-aaa",
                "cid-modified", "hash-bbb-v2",
                "cid-added", "hash-ddd"
        );

        AtomicReference<Set<String>> capturedIds = new AtomicReference<>();
        InvalidationResult result = invalidator.diffAndInvalidate(
                previous,
                next,
                "os-2026-12-10T1200Z-a1b2c3",
                (ids, ver, reason) -> {
                    capturedIds.set(ids);
                    return ids.size();
                }
        );

        assertThat(result.diff().unchangedCount()).isEqualTo(1L);
        assertThat(result.diff().addedCanonicalIds()).containsExactly("cid-added");
        assertThat(result.diff().modifiedCanonicalIds()).containsExactly("cid-modified");
        assertThat(result.diff().removedCanonicalIds()).containsExactly("cid-removed");
        assertThat(result.diff().canonicalIdsToInvalidate())
                .containsExactlyInAnyOrder("cid-modified", "cid-removed");
        assertThat(capturedIds.get()).containsExactlyInAnyOrder("cid-modified", "cid-removed");
        assertThat(result.invalidatedWhitelistEntries()).isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void canaryFailureAbortsBeforeAliasSwap() throws Exception {
        OpenSearchClient mockClient = mock(OpenSearchClient.class);
        OpenSearchIndicesClient mockIndices = mock(OpenSearchIndicesClient.class);
        when(mockClient.indices()).thenReturn(mockIndices);

        SearchResponse<SanctionedEntityDocument> zeroHitsResponse = mock(SearchResponse.class);
        HitsMetadata<SanctionedEntityDocument> hitsMeta = mock(HitsMetadata.class);
        when(zeroHitsResponse.hits()).thenReturn(hitsMeta);
        when(hitsMeta.total()).thenReturn(TotalHits.of(t -> t.value(0L).relation(TotalHitsRelation.Eq)));
        when(mockClient.search(any(SearchRequest.class), eq(SanctionedEntityDocument.class)))
                .thenReturn(zeroHitsResponse);

        OpenSearchIndexLifecycleService service = new OpenSearchIndexLifecycleService(
                mockClient,
                new OpenSearchIndexSchemaFactory(objectMapper),
                new DeltaWhitelistInvalidator()
        );

        List<CanaryQuery> fiveCanaries = List.of(
                new CanaryQuery("C1", "Must find active docs", Query.of(q -> q.matchAll(m -> m)), 1L, Long.MAX_VALUE),
                new CanaryQuery("C2", "c2", Query.of(q -> q.matchAll(m -> m)), 1L, Long.MAX_VALUE),
                new CanaryQuery("C3", "c3", Query.of(q -> q.matchAll(m -> m)), 1L, Long.MAX_VALUE),
                new CanaryQuery("C4", "c4", Query.of(q -> q.matchAll(m -> m)), 1L, Long.MAX_VALUE),
                new CanaryQuery("C5", "c5", Query.of(q -> q.matchAll(m -> m)), 1L, Long.MAX_VALUE)
        );

        assertThatThrownBy(() -> service.runCanarySmokeQueries("sanctions_entities_test", fiveCanaries))
                .isInstanceOf(CanaryVerificationException.class)
                .hasMessageContaining("C1");

        verify(mockIndices, never()).updateAliases(any(UpdateAliasesRequest.class));
    }
}
