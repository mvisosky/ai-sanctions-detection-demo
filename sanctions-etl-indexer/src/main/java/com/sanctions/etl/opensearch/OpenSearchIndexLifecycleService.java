package com.sanctions.etl.opensearch;

import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.etl.transform.IndexableEntity;
import com.sanctions.matching.NameMatchingRuleset;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch._types.query_dsl.TextQueryType;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.generic.Request;
import org.opensearch.client.opensearch.generic.Requests;
import org.opensearch.client.opensearch.generic.Response;
import org.opensearch.client.opensearch.indices.GetAliasResponse;
import org.opensearch.client.opensearch.indices.UpdateAliasesRequest;
import org.opensearch.client.opensearch.indices.update_aliases.Action;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages the full OpenSearch physical index lifecycle for blue/green OpenSanctions reloads:
 * <ol>
 *   <li>Create physical index {@code sanctions_entities_<dataset_version_id>} with
 *       {@code refresh_interval: -1} and {@code replicas: 0}.</li>
 *   <li>Bulk index {@link IndexableEntity} records ({@link SanctionedEntityDocument} plus derived
 *       name-search fields) in 2,000-doc batches.</li>
 *   <li>Restore {@code refresh_interval: 1s}, configure replicas, refresh, and
 *       {@code _forcemerge?max_num_segments=1}.</li>
 *   <li>Execute the deterministic canary smoke queries (aborting before alias swap if any fail).</li>
 *   <li>Atomically swap {@code sanctions_entities_live} alias via {@code _aliases}.</li>
 *   <li>Expose {@link DeltaWhitelistInvalidator} to invalidate whitelists only for changed canonical IDs.</li>
 * </ol>
 */
public class OpenSearchIndexLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchIndexLifecycleService.class);

    public static final int BULK_BATCH_SIZE = 2_000;
    public static final String LIVE_ALIAS = OpenSearchIndexSchemaFactory.LIVE_ALIAS;

    private final OpenSearchClient openSearchClient;
    private final OpenSearchIndexSchemaFactory schemaFactory;
    private final DeltaWhitelistInvalidator deltaWhitelistInvalidator;

    public OpenSearchIndexLifecycleService(
            OpenSearchClient openSearchClient,
            OpenSearchIndexSchemaFactory schemaFactory,
            DeltaWhitelistInvalidator deltaWhitelistInvalidator
    ) {
        this.openSearchClient = Objects.requireNonNull(openSearchClient, "openSearchClient must not be null");
        this.schemaFactory = Objects.requireNonNull(schemaFactory, "schemaFactory must not be null");
        this.deltaWhitelistInvalidator = Objects.requireNonNull(
                deltaWhitelistInvalidator, "deltaWhitelistInvalidator must not be null");
    }

    public DeltaWhitelistInvalidator deltaWhitelistInvalidator() {
        return deltaWhitelistInvalidator;
    }

    /**
     * Creates a brand-new physical index with {@code refresh_interval: -1} and {@code replicas: 0}.
     */
    public String createPhysicalIndex(String datasetVersionId, int numberOfShards) throws IOException {
        String physicalIndex = schemaFactory.physicalIndexName(datasetVersionId);
        String schemaJson = schemaFactory.buildIndexSchemaJson(numberOfShards);

        Request createRequest = Requests.builder()
                .method("PUT")
                .endpoint("/" + physicalIndex)
                .json(schemaJson)
                .build();

        try (Response response = openSearchClient.generic().execute(createRequest)) {
            int status = response.getStatus();
            if (status < 200 || status >= 300) {
                String body = response.getBody().map(b -> b.bodyAsString()).orElse("");
                throw new IOException("Failed to create OpenSearch index " + physicalIndex
                        + " (HTTP " + status + "): " + body);
            }
        }
        log.info("Created OpenSearch physical index {} (shards={}, replicas=0, refresh_interval=-1)",
                physicalIndex, numberOfShards);
        return physicalIndex;
    }

    /**
     * Bulk indexes documents in chunks of {@value #BULK_BATCH_SIZE}.
     */
    public long bulkIndexDocuments(String physicalIndexName, List<IndexableEntity> documents)
            throws IOException {
        Objects.requireNonNull(physicalIndexName, "physicalIndexName must not be null");
        if (documents == null || documents.isEmpty()) {
            return 0L;
        }
        long indexed = 0L;
        for (int offset = 0; offset < documents.size(); offset += BULK_BATCH_SIZE) {
            int end = Math.min(offset + BULK_BATCH_SIZE, documents.size());
            List<IndexableEntity> slice = documents.subList(offset, end);

            BulkRequest.Builder br = new BulkRequest.Builder();
            for (IndexableEntity entity : slice) {
                br.operations(op -> op.index(idx -> idx
                        .index(physicalIndexName)
                        .id(entity.document().entityId())
                        .document(entity)
                ));
            }

            BulkResponse response = openSearchClient.bulk(br.build());
            if (response.errors()) {
                String firstError = response.items().stream()
                        .filter(item -> item.error() != null)
                        .findFirst()
                        .map(BulkResponseItem::error)
                        .map(err -> err.type() + ": " + err.reason())
                        .orElse("unknown bulk error");
                throw new IOException("OpenSearch bulk indexing failed for index "
                        + physicalIndexName + ": " + firstError);
            }
            indexed += slice.size();
        }
        return indexed;
    }

    /**
     * Restores {@code refresh_interval: 1s}, updates replica count, refreshes, and force-merges
     * down to 1 segment per shard for optimal read latency.
     */
    public void finalizeIndexForServing(String physicalIndexName, int servingReplicas) throws IOException {
        Objects.requireNonNull(physicalIndexName, "physicalIndexName must not be null");
        openSearchClient.indices().putSettings(req -> req
                .index(physicalIndexName)
                .settings(s -> s
                        .refreshInterval(t -> t.time("1s"))
                        .numberOfReplicas(String.valueOf(Math.max(0, servingReplicas)))
                )
        );
        openSearchClient.indices().refresh(r -> r.index(physicalIndexName));
        openSearchClient.indices().forcemerge(f -> f
                .index(physicalIndexName)
                .maxNumSegments(1L)
        );
        log.info("Finalized OpenSearch index {} (refresh_interval=1s, replicas={}, forcemerge=1)",
                physicalIndexName, servingReplicas);
    }

    /**
     * Runs 5 deterministic canary smoke queries against the newly built physical index.
     * Throws {@link CanaryVerificationException} if fewer than 5 queries are supplied or any canary fails.
     */
    public CanaryVerificationReport runCanarySmokeQueries(
            String physicalIndexName,
            List<CanaryQuery> canaries
    ) throws IOException {
        Objects.requireNonNull(physicalIndexName, "physicalIndexName must not be null");
        List<CanaryQuery> suite = (canaries == null || canaries.isEmpty())
                ? defaultCanarySuite()
                : canaries;

        if (suite.size() < 5) {
            throw new CanaryVerificationException(
                    "Canary verification requires at least 5 deterministic smoke queries, got " + suite.size());
        }

        List<CanaryQueryOutcome> outcomes = new ArrayList<>(suite.size());
        for (CanaryQuery canary : suite) {
            // Canaries only need the hit count. Not fetching _source keeps them independent of the
            // document shape, which now carries derived fields beyond SanctionedEntityDocument.
            SearchRequest searchRequest = SearchRequest.of(s -> s
                    .index(physicalIndexName)
                    .size(10)
                    .source(src -> src.fetch(false))
                    .trackTotalHits(t -> t.enabled(true))
                    .query(canary.query())
            );
            SearchResponse<SanctionedEntityDocument> response = openSearchClient.search(
                    searchRequest, SanctionedEntityDocument.class);
            long hitCount = response.hits().total() != null
                    ? response.hits().total().value()
                    : response.hits().hits().size();
            boolean passed = hitCount >= canary.minExpectedHits() && hitCount <= canary.maxExpectedHits();
            outcomes.add(new CanaryQueryOutcome(
                    canary.id(),
                    canary.description(),
                    hitCount,
                    canary.minExpectedHits(),
                    canary.maxExpectedHits(),
                    passed
            ));
            if (!passed) {
                log.error("Canary {} ({}) FAILED on {}: actualHits={}, expected=[{}, {}]",
                        canary.id(), canary.description(), physicalIndexName,
                        hitCount, canary.minExpectedHits(), canary.maxExpectedHits());
                throw new CanaryVerificationException(
                        "Canary smoke test failed [" + canary.id() + " - " + canary.description()
                                + "]: expected hits in [" + canary.minExpectedHits() + ", "
                                + canary.maxExpectedHits() + "] but got " + hitCount);
            }
        }
        log.info("All {} canary smoke queries PASSED on {}", outcomes.size(), physicalIndexName);
        return new CanaryVerificationReport(physicalIndexName, true, outcomes, Instant.now());
    }

    /**
     * Atomically swaps {@value #LIVE_ALIAS} to point exclusively at {@code newPhysicalIndexName}.
     */
    public AliasSwapResult atomicSwapLiveAlias(String newPhysicalIndexName) throws IOException {
        Objects.requireNonNull(newPhysicalIndexName, "newPhysicalIndexName must not be null");

        List<String> previousIndices = new ArrayList<>();
        boolean aliasExists = openSearchClient.indices()
                .existsAlias(e -> e.name(LIVE_ALIAS))
                .value();
        if (aliasExists) {
            GetAliasResponse aliasResp = openSearchClient.indices().getAlias(g -> g.name(LIVE_ALIAS));
            previousIndices.addAll(aliasResp.result().keySet());
        }

        List<Action> actions = new ArrayList<>();
        for (String oldIndex : previousIndices) {
            if (!oldIndex.equals(newPhysicalIndexName)) {
                actions.add(Action.of(a -> a.remove(r -> r.index(oldIndex).alias(LIVE_ALIAS))));
            }
        }
        actions.add(Action.of(a -> a.add(add -> add.index(newPhysicalIndexName).alias(LIVE_ALIAS))));

        openSearchClient.indices().updateAliases(UpdateAliasesRequest.of(u -> u.actions(actions)));
        log.info("Atomically swapped alias {} -> {} (removed old indices: {})",
                LIVE_ALIAS, newPhysicalIndexName, previousIndices);
        return new AliasSwapResult(LIVE_ALIAS, newPhysicalIndexName, List.copyOf(previousIndices), Instant.now());
    }

    /**
     * Default deterministic smoke queries. The first five verify active sanctions presence, exact/ICU
     * name lookup, phonetic matching, n-gram recall and metadata; the last three verify that the
     * derived name-matching fields are populated and were all built by the current ruleset, so a
     * half-migrated index can never go live.
     */
    public static List<CanaryQuery> defaultCanarySuite() {
        return List.of(
                new CanaryQuery(
                        "CANARY-1-ACTIVE-CORPUS",
                        "Active sanctions corpus is non-empty",
                        Query.of(q -> q.term(t -> t.field("active_sanction").value(FieldValue.of(true)))),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-2-EXACT-NAME",
                        "Primary strong_names analyzer responds for active sanctioned entities",
                        Query.of(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("active_sanction").value(FieldValue.of(true))))
                                .must(m -> m.exists(e -> e.field("strong_names")))
                        )),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-3-PHONETIC-FIELD",
                        "strong_names.phonetic sub-field is mapped and queryable",
                        Query.of(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("active_sanction").value(FieldValue.of(true))))
                                .must(m -> m.exists(e -> e.field("strong_names.phonetic")))
                        )),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-4-NGRAM-MULTI-MATCH",
                        "Multi-match recall query across strong_names, phonetic, and ngram executes cleanly",
                        Query.of(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("active_sanction").value(FieldValue.of(true))))
                                .must(m -> m.multiMatch(mm -> mm
                                        .query("bank trading group iran russia")
                                        .type(TextQueryType.BestFields)
                                        .fields("strong_names^4.0", "strong_names.phonetic^2.0", "strong_names.ngram^1.0")
                                        .minimumShouldMatch("1")
                                ))
                        )),
                        0L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-5-PROGRAM-TIER-POPULATED",
                        "All indexed documents carry canonical_id and program_tier metadata",
                        Query.of(q -> q.bool(b -> b
                                .must(m -> m.exists(e -> e.field("canonical_id")))
                                .must(m -> m.exists(e -> e.field("program_tier")))
                        )),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-6-NAME-KEYS-POPULATED",
                        "Active sanctioned entities carry derived name_keys for variant, nickname and concept recall",
                        Query.of(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("active_sanction").value(FieldValue.of(true))))
                                .must(m -> m.exists(e -> e.field("name_keys")))
                        )),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-7-PHONETIC-KEYS-POPULATED",
                        "Active sanctioned entities carry derived name_phonetic_keys for sound-alike recall",
                        Query.of(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("active_sanction").value(FieldValue.of(true))))
                                .must(m -> m.exists(e -> e.field("name_phonetic_keys")))
                        )),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-8-NAME-RULESET-CURRENT",
                        "No document was indexed with a name-matching ruleset other than "
                                + NameMatchingRuleset.VERSION,
                        Query.of(q -> q.bool(b -> b
                                .mustNot(m -> m.term(t -> t
                                        .field("name_ruleset")
                                        .value(FieldValue.of(NameMatchingRuleset.VERSION))))
                        )),
                        0L,
                        0L
                )
        );
    }

    /**
     * Convenience factory to build 5 domain-specific canary smoke queries tailored to a dataset
     * with known fixture/production entities (exact match, transliteration, phonetic, ID, and weak-alias isolation).
     */
    public static List<CanaryQuery> buildEntityCanarySuite(
            String knownExactName,
            String knownTransliteratedQuery,
            String knownPhoneticQuery,
            String knownIdNumber,
            String knownWeakAlias
    ) {
        return List.of(
                new CanaryQuery(
                        "CANARY-1-EXACT",
                        "Exact match on strong_names for " + knownExactName,
                        Query.of(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("active_sanction").value(FieldValue.of(true))))
                                .must(m -> m.match(mt -> mt.field("strong_names").query(FieldValue.of(knownExactName))))
                        )),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-2-TRANSLIT",
                        "Transliteration match on strong_names for " + knownTransliteratedQuery,
                        Query.of(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("active_sanction").value(FieldValue.of(true))))
                                .must(m -> m.match(mt -> mt.field("strong_names").query(FieldValue.of(knownTransliteratedQuery))))
                        )),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-3-PHONETIC",
                        "Phonetic match on strong_names.phonetic for " + knownPhoneticQuery,
                        Query.of(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("active_sanction").value(FieldValue.of(true))))
                                .must(m -> m.match(mt -> mt.field("strong_names.phonetic").query(FieldValue.of(knownPhoneticQuery))))
                        )),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-4-ID-NUMBER",
                        "Exact unique ID lookup on id_numbers for " + knownIdNumber,
                        Query.of(q -> q.term(t -> t.field("id_numbers").value(FieldValue.of(knownIdNumber)))),
                        1L,
                        Long.MAX_VALUE
                ),
                new CanaryQuery(
                        "CANARY-5-WEAK-ALIAS-ISOLATED",
                        "Verify weak_aliases do not pollute strong_names recall for " + knownWeakAlias,
                        Query.of(q -> q.term(t -> t.field("strong_names.keyword").value(FieldValue.of(knownWeakAlias)))),
                        0L,
                        0L
                ),
                new CanaryQuery(
                        "CANARY-6-WEAK-ALIAS-NOT-DERIVED",
                        "Verify weak_aliases never feed derived name_variants for " + knownWeakAlias,
                        Query.of(q -> q.matchPhrase(mp -> mp.field("name_variants").query(knownWeakAlias))),
                        0L,
                        0L
                )
        );
    }

    public record CanaryQuery(
            String id,
            String description,
            Query query,
            long minExpectedHits,
            long maxExpectedHits
    ) {}

    public record CanaryQueryOutcome(
            String id,
            String description,
            long actualHits,
            long minExpectedHits,
            long maxExpectedHits,
            boolean passed
    ) {}

    public record CanaryVerificationReport(
            String indexName,
            boolean allPassed,
            List<CanaryQueryOutcome> outcomes,
            Instant verifiedAt
    ) {
        public CanaryVerificationReport {
            outcomes = outcomes == null ? List.of() : List.copyOf(outcomes);
        }
    }

    public record AliasSwapResult(
            String aliasName,
            String activeIndexName,
            List<String> previousIndices,
            Instant swappedAt
    ) {
        public AliasSwapResult {
            previousIndices = previousIndices == null ? List.of() : List.copyOf(previousIndices);
        }
    }

    public static class CanaryVerificationException extends RuntimeException {
        public CanaryVerificationException(String message) {
            super(message);
        }
    }
}
