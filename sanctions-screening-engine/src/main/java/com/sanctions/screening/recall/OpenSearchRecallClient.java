package com.sanctions.screening.recall;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ibm.icu.text.Transliterator;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.spi.NameEmbeddingPort;
import com.sanctions.domain.spi.SanctionEntityLookupPort;
import com.sanctions.matching.NameKind;
import com.sanctions.matching.NameMatcher;
import com.sanctions.matching.NameMatchingRuleset;
import com.sanctions.matching.keys.NameSearchKeys;
import com.sanctions.matching.keys.NameSearchKeys.QueryKeys;
import com.sanctions.matching.keys.NameSearchKeys.TokenKeys;
import com.sanctions.matching.text.ScriptAwareRomanizer.Romanization;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.query_dsl.BoolQuery;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch._types.query_dsl.TextQueryType;
import org.opensearch.client.opensearch.core.GetResponse;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.search.Hit;
import org.opensearch.client.opensearch.generic.Request;
import org.opensearch.client.opensearch.generic.Requests;
import org.opensearch.client.opensearch.generic.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Stage 1 OpenSearch high-recall client querying {@code sanctions_entities_live}.
 * <ul>
 *   <li>{@code size: 75}</li>
 *   <li>{@code filter: active_sanction=true}</li>
 *   <li>{@code must}: at least one of the name clauses below</li>
 *   <li>Soft {@code should} boosters: {@code countries^1.5}, {@code birth_years^2.0}, {@code id_numbers^10.0}</li>
 * </ul>
 *
 * <p>Name clauses, per screened name:
 * <ol>
 *   <li>{@code multi_match} ({@code best_fields}, {@code minimum_should_match: "75%"}) over
 *       {@code strong_names^4.0}, {@code strong_names.phonetic^2.0}, {@code strong_names.ngram^1.0};</li>
 *   <li>the same match for each alternative romanization of the name, also over {@code name_variants};</li>
 *   <li>per-word {@code terms} groups on {@code name_keys} (spelling variant, stem, nickname class,
 *       business concept), 75% of words required, plus the whole-name key;</li>
 *   <li>per-word groups matching on {@code name_phonetic_keys} or {@code name_keys}, every word
 *       required for names of one or two words;</li>
 *   <li>{@code match} on {@code strong_names.ngram} with {@code minimum_should_match: "40%"} for typos.</li>
 * </ol>
 * Clauses 2 to 5 rely on fields written by the ETL under the current name-matching ruleset. When the
 * live index was built by a different ruleset, only clause 1 runs.
 *
 * <p>When an embedding model is configured, organisation names are additionally searched by vector
 * similarity in a second request, and the results are merged into the candidate set.
 */
@Component
public class OpenSearchRecallClient implements CandidateRecallPort, SanctionEntityLookupPort {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchRecallClient.class);

    public static final String DEFAULT_LIVE_ALIAS = "sanctions_entities_live";
    public static final int DEFAULT_RECALL_SIZE = 75;
    public static final String MINIMUM_SHOULD_MATCH = "75%";
    public static final String NGRAM_MINIMUM_SHOULD_MATCH = "40%";

    public static final float COUNTRY_BOOST = 1.5f;
    public static final float BIRTH_YEAR_BOOST = 2.0f;
    public static final float ID_NUMBER_BOOST = 10.0f;
    public static final float NAME_KEY_BOOST = 3.0f;
    public static final float PHONETIC_KEY_BOOST = 1.5f;
    public static final float NGRAM_BOOST = 0.5f;

    /** Number of nearest organisation-name vectors requested from the semantic search. */
    public static final int SEMANTIC_K = 25;

    public static final List<String> STRONG_NAME_FIELDS = List.of(
            "strong_names^4.0",
            "strong_names.phonetic^2.0",
            "strong_names.ngram^1.0"
    );

    public static final String FIELD_NAME_VARIANTS = "name_variants";
    public static final String FIELD_NAME_KEYS = "name_keys";
    public static final String FIELD_NAME_PHONETIC_KEYS = "name_phonetic_keys";
    public static final String FIELD_NAME_RULESET = "name_ruleset";
    public static final String FIELD_NAME_VECTORS = "name_vectors";
    public static final String FIELD_NGRAM = "strong_names.ngram";

    /** Fields searched for an alternative romanization of the screened name. */
    public static final List<String> VARIANT_NAME_FIELDS = List.of("strong_names^4.0", FIELD_NAME_VARIANTS + "^4.0");
    /** The generic romanization is already matched against strong names by the first clause. */
    public static final List<String> VARIANT_ONLY_FIELDS = List.of(FIELD_NAME_VARIANTS + "^4.0");

    /** Derived fields that are only searched, never read back. */
    private static final List<String> SEARCH_ONLY_FIELDS = List.of(
            FIELD_NAME_KEYS, FIELD_NAME_PHONETIC_KEYS, FIELD_NAME_RULESET, FIELD_NAME_VECTORS);
    /** Every derived field; none of them belongs to {@link SanctionedEntityDocument}. */
    private static final List<String> ALL_DERIVED_FIELDS = List.of(
            FIELD_NAME_VARIANTS, FIELD_NAME_KEYS, FIELD_NAME_PHONETIC_KEYS, FIELD_NAME_RULESET, FIELD_NAME_VECTORS);

    private static final Duration RULESET_CHECK_INTERVAL = Duration.ofMinutes(5);

    private static final Transliterator LATIN_ASCII = Transliterator.getInstance("Any-Latin; Latin-ASCII");
    private static final Pattern NON_ALNUM = Pattern.compile("[^A-Z0-9]");
    private static final Pattern YEAR_PATTERN = Pattern.compile("^(\\d{4})\\b");
    private static final ObjectMapper HIT_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final OpenSearchClient openSearchClient;
    private final String liveAlias;
    private final int recallSize;
    private final NameMatcher nameMatcher;
    private final NameSearchKeys searchKeys;
    private final NameEmbeddingPort embeddingPort;

    private volatile long rulesetCheckedAtNanos;
    private volatile boolean rulesetChecked;
    private volatile boolean rulesetCurrent = true;

    @Autowired
    public OpenSearchRecallClient(
            OpenSearchClient openSearchClient,
            @Value("${sanctions.opensearch.live-alias:sanctions_entities_live}") String liveAlias,
            NameMatcher nameMatcher,
            ObjectProvider<NameEmbeddingPort> embeddingPortProvider
    ) {
        this(openSearchClient, liveAlias, DEFAULT_RECALL_SIZE, nameMatcher,
                embeddingPortProvider.getIfAvailable(() -> NameEmbeddingPort.DISABLED));
    }

    public OpenSearchRecallClient(OpenSearchClient openSearchClient, String liveAlias) {
        this(openSearchClient, liveAlias, DEFAULT_RECALL_SIZE);
    }

    public OpenSearchRecallClient(OpenSearchClient openSearchClient, String liveAlias, int recallSize) {
        this(openSearchClient, liveAlias, recallSize, new NameMatcher(), NameEmbeddingPort.DISABLED);
    }

    public OpenSearchRecallClient(
            OpenSearchClient openSearchClient,
            String liveAlias,
            int recallSize,
            NameMatcher nameMatcher,
            NameEmbeddingPort embeddingPort
    ) {
        this.openSearchClient = Objects.requireNonNull(openSearchClient, "openSearchClient must not be null");
        this.liveAlias = (liveAlias == null || liveAlias.isBlank()) ? DEFAULT_LIVE_ALIAS : liveAlias.trim();
        this.recallSize = recallSize > 0 ? recallSize : DEFAULT_RECALL_SIZE;
        this.nameMatcher = Objects.requireNonNull(nameMatcher, "nameMatcher must not be null");
        this.searchKeys = new NameSearchKeys(nameMatcher.analyzer());
        this.embeddingPort = embeddingPort == null ? NameEmbeddingPort.DISABLED : embeddingPort;
    }

    @Override
    public List<SanctionedEntityDocument> recallCandidates(ScreeningRequest request) {
        return recallWithSignals(request).stream().map(RecalledCandidate::entity).toList();
    }

    @Override
    public List<RecalledCandidate> recallWithSignals(ScreeningRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        List<String> queryNames = extractQueryNames(request);
        List<String> normalizedIds = extractNormalizedIds(request);
        if (queryNames.isEmpty() && normalizedIds.isEmpty()) {
            return List.of();
        }

        boolean derivedChannels = isIndexRulesetCurrent();
        SearchRequest searchRequest = buildRecallSearchRequest(request, derivedChannels);
        Map<String, RecalledCandidate> candidates = new LinkedHashMap<>();
        try {
            SearchResponse<ObjectNode> response = openSearchClient.search(searchRequest, ObjectNode.class);
            for (Hit<ObjectNode> hit : response.hits().hits()) {
                RecalledCandidate candidate = toCandidate(hit.source());
                if (candidate != null) {
                    candidates.putIfAbsent(candidate.entity().entityId(), candidate);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "OpenSearch Stage 1 recall query failed against alias " + liveAlias, ex);
        }

        if (derivedChannels) {
            mergeSemanticCandidates(request, candidates);
        }
        return List.copyOf(candidates.values());
    }

    @Override
    public Optional<SanctionedEntityDocument> findByEntityId(String entityId) {
        if (entityId == null || entityId.isBlank()) {
            return Optional.empty();
        }
        try {
            // Derived search fields are excluded: they are not part of the domain document and must
            // never reach the triage agent through get_sanction_entity.
            GetResponse<SanctionedEntityDocument> response = openSearchClient.get(
                    g -> g.index(liveAlias).id(entityId.trim()).sourceExcludes(ALL_DERIVED_FIELDS),
                    SanctionedEntityDocument.class
            );
            if (response.found() && response.source() != null) {
                return Optional.of(response.source());
            }
            return Optional.empty();
        } catch (IOException ex) {
            log.warn("OpenSearch lookup failed for entityId={} on {}: {}", entityId, liveAlias, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Builds the exact OpenSearch Stage 1 {@link SearchRequest}, with every name clause, for
     * inspection and execution.
     */
    public SearchRequest buildRecallSearchRequest(ScreeningRequest request) {
        return buildRecallSearchRequest(request, true);
    }

    /**
     * @param derivedChannels when {@code false}, only the clause over {@code strong_names} is built;
     *                        used while the live index predates the current name-matching ruleset
     */
    public SearchRequest buildRecallSearchRequest(ScreeningRequest request, boolean derivedChannels) {
        List<String> queryNames = extractQueryNames(request);
        List<String> countries = extractCountries(request);
        List<Integer> birthYears = extractBirthYears(request);
        List<String> normalizedIds = extractNormalizedIds(request);

        BoolQuery.Builder boolBuilder = new BoolQuery.Builder();

        // Mandatory filter: only active sanctions
        boolBuilder.filter(f -> f.term(t -> t
                .field("active_sanction")
                .value(FieldValue.of(true))
        ));

        // Mandatory must: at least one name clause, or an ID match when no name was given
        if (!queryNames.isEmpty()) {
            boolBuilder.must(buildNameRecallQuery(request, queryNames, derivedChannels));
        } else if (!normalizedIds.isEmpty()) {
            List<FieldValue> idValues = normalizedIds.stream().map(FieldValue::of).toList();
            boolBuilder.must(m -> m.terms(t -> t
                    .field("id_numbers")
                    .terms(tf -> tf.value(idValues))
            ));
        }

        // Soft should boosters: countries^1.5, birth_years^2.0, id_numbers^10.0
        if (!countries.isEmpty()) {
            List<FieldValue> countryValues = countries.stream().map(FieldValue::of).toList();
            boolBuilder.should(s -> s.terms(t -> t
                    .field("countries")
                    .terms(tf -> tf.value(countryValues))
                    .boost(COUNTRY_BOOST)
            ));
        }

        if (!birthYears.isEmpty()) {
            List<FieldValue> yearValues = birthYears.stream().map(y -> FieldValue.of(y.longValue())).toList();
            boolBuilder.should(s -> s.terms(t -> t
                    .field("birth_years")
                    .terms(tf -> tf.value(yearValues))
                    .boost(BIRTH_YEAR_BOOST)
            ));
        }

        if (!normalizedIds.isEmpty()) {
            List<FieldValue> idValues = normalizedIds.stream().map(FieldValue::of).toList();
            boolBuilder.should(s -> s.terms(t -> t
                    .field("id_numbers")
                    .terms(tf -> tf.value(idValues))
                    .boost(ID_NUMBER_BOOST)
            ));
        }

        return new SearchRequest.Builder()
                .index(liveAlias)
                .size(recallSize)
                .source(s -> s.filter(f -> f.excludes(SEARCH_ONLY_FIELDS)))
                .query(q -> q.bool(boolBuilder.build()))
                .build();
    }

    // ------------------------------------------------------------------------------ name clauses

    private Query buildNameRecallQuery(ScreeningRequest request, List<String> queryNames, boolean derivedChannels) {
        List<Query> clauses = new ArrayList<>();
        for (String name : queryNames) {
            clauses.add(buildNameMultiMatchQuery(effectiveLatinQuery(name), STRONG_NAME_FIELDS));
        }
        if (derivedChannels) {
            Set<QueryKeys> seenReadings = new HashSet<>();
            for (String name : queryNames) {
                addRomanizationClauses(clauses, name);
                for (NameKind kind : readingKinds(request, name)) {
                    for (QueryKeys reading : searchKeys.forQuery(name, kind)) {
                        if (seenReadings.add(reading)) {
                            addKeyClauses(clauses, reading);
                        }
                    }
                }
                clauses.add(Query.of(q -> q.match(m -> m
                        .field(FIELD_NGRAM)
                        .query(FieldValue.of(effectiveLatinQuery(name)))
                        .minimumShouldMatch(NGRAM_MINIMUM_SHOULD_MATCH)
                        .boost(NGRAM_BOOST))));
            }
        }
        if (clauses.size() == 1) {
            return clauses.getFirst();
        }
        BoolQuery.Builder anyClause = new BoolQuery.Builder().minimumShouldMatch("1");
        for (Query clause : clauses) {
            anyClause.should(clause);
        }
        return Query.of(q -> q.bool(anyClause.build()));
    }

    /** Matches each romanization of the screened name against stored names and derived variants. */
    private void addRomanizationClauses(List<Query> clauses, String name) {
        List<Romanization> romanizations = nameMatcher.analyzer().romanizer().romanize(name);
        for (int i = 0; i < romanizations.size(); i++) {
            String text = romanizations.get(i).text();
            clauses.add(buildNameMultiMatchQuery(text, i == 0 ? VARIANT_ONLY_FIELDS : VARIANT_NAME_FIELDS));
        }
    }

    private void addKeyClauses(List<Query> clauses, QueryKeys reading) {
        List<Query> nameKeyGroups = new ArrayList<>();
        List<Query> soundOrNameGroups = new ArrayList<>();
        boolean anyPhonetic = false;
        for (TokenKeys token : reading.tokens()) {
            Query byNameKey = termsQuery(FIELD_NAME_KEYS, token.nameKeys());
            Query bySound = termsQuery(FIELD_NAME_PHONETIC_KEYS, token.phoneticKeys());
            if (byNameKey != null) {
                nameKeyGroups.add(byNameKey);
            }
            anyPhonetic |= bySound != null;
            Query either = eitherOf(byNameKey, bySound);
            if (either != null) {
                soundOrNameGroups.add(either);
            }
        }

        if (!nameKeyGroups.isEmpty()) {
            clauses.add(wordGroups(nameKeyGroups, MINIMUM_SHOULD_MATCH, NAME_KEY_BOOST));
        }
        if (reading.squashedKey() != null) {
            clauses.add(Query.of(q -> q.term(t -> t
                    .field(FIELD_NAME_KEYS)
                    .value(FieldValue.of(reading.squashedKey()))
                    .boost(NAME_KEY_BOOST))));
        }
        if (anyPhonetic) {
            // A sound-alike is weaker evidence than a spelling key, so short names need every word.
            String required = soundOrNameGroups.size() <= 2 ? "100%" : MINIMUM_SHOULD_MATCH;
            clauses.add(wordGroups(soundOrNameGroups, required, PHONETIC_KEY_BOOST));
        }
    }

    /** One optional clause per word of the name, of which {@code minimumShouldMatch} must match. */
    private static Query wordGroups(List<Query> groups, String minimumShouldMatch, float boost) {
        BoolQuery.Builder words = new BoolQuery.Builder()
                .minimumShouldMatch(minimumShouldMatch)
                .boost(boost);
        for (Query group : groups) {
            words.should(group);
        }
        return Query.of(q -> q.bool(words.build()));
    }

    /** A {@code terms} query on {@code field}, or {@code null} when there are no values to match. */
    private static Query termsQuery(String field, Collection<String> values) {
        if (values.isEmpty()) {
            return null;
        }
        List<FieldValue> fieldValues = values.stream().map(FieldValue::of).toList();
        return Query.of(q -> q.terms(t -> t.field(field).terms(tf -> tf.value(fieldValues))));
    }

    /** Matches when either query matches; tolerates one of them being absent. */
    private static Query eitherOf(Query first, Query second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return Query.of(q -> q.bool(b -> b.should(first).should(second).minimumShouldMatch("1")));
    }

    /**
     * How a screened name may be read. A company name is an organisation; a party name is read both
     * ways unless it is declared a vessel, because storefronts often put a company in the name field.
     */
    private static List<NameKind> readingKinds(ScreeningRequest request, String name) {
        boolean isCompanyField = request.companyName() != null && name.equals(request.companyName().trim());
        if (isCompanyField) {
            return List.of(NameKind.ORGANIZATION);
        }
        EntitySchemaType hint = request.entityTypeHint();
        if (hint == EntitySchemaType.VESSEL) {
            return List.of(NameKind.OTHER);
        }
        if (hint != null && hint.isCorporate()) {
            return List.of(NameKind.ORGANIZATION, NameKind.PERSON);
        }
        return List.of(NameKind.PERSON, NameKind.ORGANIZATION);
    }

    private static Query buildNameMultiMatchQuery(String query, List<String> fields) {
        return Query.of(q -> q.multiMatch(mm -> mm
                .query(query)
                .type(TextQueryType.BestFields)
                .fields(fields)
                .minimumShouldMatch(MINIMUM_SHOULD_MATCH)
        ));
    }

    private static String effectiveLatinQuery(String rawName) {
        String transliterated = LATIN_ASCII.transliterate(rawName).trim();
        return transliterated.isEmpty() ? rawName.trim() : transliterated;
    }

    // -------------------------------------------------------------------------- semantic recall

    /**
     * Searches organisation-name vectors for the screened name and merges the hits into
     * {@code candidates}. A failure here never fails the screening: the lexical candidates stand.
     */
    private void mergeSemanticCandidates(ScreeningRequest request, Map<String, RecalledCandidate> candidates) {
        if (!embeddingPort.isEnabled()) {
            return;
        }
        for (String name : semanticQueryNames(request)) {
            try {
                float[] vector = embeddingPort.embed(name);
                for (SemanticHit hit : searchByVector(vector)) {
                    RecalledCandidate existing = candidates.get(hit.candidate().entity().entityId());
                    RecalledCandidate base = existing != null ? existing : hit.candidate();
                    if (base.semanticSimilarity() == null || hit.cosine() > base.semanticSimilarity()) {
                        candidates.put(base.entity().entityId(),
                                base.withSemanticSignal(hit.cosine(), hit.matchedName(), embeddingPort.modelId()));
                    }
                }
            } catch (IOException | RuntimeException ex) {
                log.warn("Semantic name recall failed on {}; continuing with lexical candidates only: {}",
                        liveAlias, ex.toString());
                return;
            }
        }
    }

    /** Names that may be organisations: the company field, and the party name unless it is a person or vessel. */
    private static List<String> semanticQueryNames(ScreeningRequest request) {
        Set<String> names = new LinkedHashSet<>();
        if (request.companyName() != null && !request.companyName().isBlank()) {
            names.add(request.companyName().trim());
        }
        EntitySchemaType hint = request.entityTypeHint();
        boolean partyMayBeOrganisation = hint == null || hint.isCorporate();
        if (partyMayBeOrganisation && request.partyName() != null && !request.partyName().isBlank()) {
            names.add(request.partyName().trim());
        }
        return List.copyOf(names);
    }

    private List<SemanticHit> searchByVector(float[] vector) throws IOException {
        Request searchRequest = Requests.builder()
                .method("POST")
                .endpoint("/" + liveAlias + "/_search")
                .json(buildSemanticSearchBody(vector).toString())
                .build();
        try (Response response = openSearchClient.generic().execute(searchRequest)) {
            String body = response.getBody().map(b -> b.bodyAsString()).orElse("");
            if (response.getStatus() < 200 || response.getStatus() >= 300) {
                throw new IOException("Semantic name search returned HTTP " + response.getStatus() + ": " + body);
            }
            return parseSemanticHits(HIT_MAPPER.readTree(body));
        }
    }

    /**
     * Builds the nested k-NN request: the closest name vector of each entity decides its score, and
     * the matched name is returned as an inner hit.
     */
    ObjectNode buildSemanticSearchBody(float[] vector) {
        ObjectNode root = HIT_MAPPER.createObjectNode();
        root.put("size", SEMANTIC_K);
        ArrayNode excludes = root.putObject("_source").putArray("excludes");
        SEARCH_ONLY_FIELDS.forEach(excludes::add);

        ObjectNode nested = root.putObject("query").putObject("nested");
        nested.put("path", FIELD_NAME_VECTORS);
        nested.put("score_mode", "max");

        ObjectNode knn = nested.putObject("query").putObject("knn").putObject(FIELD_NAME_VECTORS + ".vector");
        ArrayNode vectorNode = knn.putArray("vector");
        for (float component : vector) {
            vectorNode.add(component);
        }
        knn.put("k", SEMANTIC_K);
        knn.putObject("filter").putObject("term").put("active_sanction", true);

        ObjectNode innerHits = nested.putObject("inner_hits");
        innerHits.put("size", 1);
        innerHits.putObject("_source").putArray("includes").add(FIELD_NAME_VECTORS + ".name");
        return root;
    }

    private List<SemanticHit> parseSemanticHits(JsonNode response) {
        List<SemanticHit> hits = new ArrayList<>();
        for (JsonNode hit : response.path("hits").path("hits")) {
            JsonNode source = hit.path("_source");
            if (!source.isObject()) {
                continue;
            }
            RecalledCandidate candidate = toCandidate((ObjectNode) source);
            if (candidate == null) {
                continue;
            }
            JsonNode inner = hit.path("inner_hits").path(FIELD_NAME_VECTORS).path("hits").path("hits").path(0);
            String matchedName = inner.path("_source").path("name").asText(null);
            double score = inner.path("_score").isNumber()
                    ? inner.path("_score").asDouble()
                    : hit.path("_score").asDouble();
            hits.add(new SemanticHit(candidate, cosineFromLuceneScore(score), matchedName));
        }
        return hits;
    }

    /** The Lucene k-NN engine reports cosine similarity as {@code (1 + cosine) / 2}. */
    static double cosineFromLuceneScore(double score) {
        return Math.max(-1.0, Math.min(1.0, 2.0 * score - 1.0));
    }

    // ----------------------------------------------------------------------------- hit handling

    /** Splits a hit into the domain document and its derived name variants. */
    private RecalledCandidate toCandidate(ObjectNode source) {
        if (source == null) {
            return null;
        }
        List<String> nameVariants = new ArrayList<>();
        JsonNode variants = source.get(FIELD_NAME_VARIANTS);
        if (variants != null && variants.isArray()) {
            variants.forEach(v -> nameVariants.add(v.asText()));
        }
        ObjectNode documentNode = source.deepCopy();
        documentNode.remove(ALL_DERIVED_FIELDS);
        try {
            SanctionedEntityDocument document = HIT_MAPPER.treeToValue(documentNode, SanctionedEntityDocument.class);
            if (document == null || document.entityId() == null) {
                return null;
            }
            return new RecalledCandidate(document, nameVariants, null, null, null);
        } catch (IOException | IllegalArgumentException ex) {
            log.warn("Skipping unreadable sanctions document from {}: {}", liveAlias, ex.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------------------- ruleset check

    /**
     * Whether the live index was built by the name-matching ruleset this engine runs. Index-side and
     * query-side keys only line up under the same ruleset, so on a mismatch the derived clauses are
     * skipped until the ETL has rebuilt the index. Checked at most every five minutes; if the check
     * itself fails, the derived clauses are kept (they match nothing on fields that do not exist).
     */
    private boolean isIndexRulesetCurrent() {
        long now = System.nanoTime();
        if (rulesetChecked && now - rulesetCheckedAtNanos < RULESET_CHECK_INTERVAL.toNanos()) {
            return rulesetCurrent;
        }
        boolean current = true;
        try {
            long documents = openSearchClient.count(c -> c
                    .index(liveAlias)
                    .query(q -> q.term(t -> t
                            .field(FIELD_NAME_RULESET)
                            .value(FieldValue.of(NameMatchingRuleset.VERSION))))
            ).count();
            current = documents > 0;
            if (!current) {
                log.warn("Live index {} has no documents built with name-matching ruleset {}; "
                                + "variant, nickname, semantic and phonetic recall are inactive until the ETL "
                                + "re-indexes it.",
                        liveAlias, NameMatchingRuleset.VERSION);
            }
        } catch (IOException | RuntimeException ex) {
            log.debug("Could not verify name-matching ruleset of {}: {}", liveAlias, ex.toString());
        }
        rulesetCurrent = current;
        rulesetCheckedAtNanos = now;
        rulesetChecked = true;
        return current;
    }

    // ------------------------------------------------------------------------ request extraction

    private static List<String> extractQueryNames(ScreeningRequest request) {
        Set<String> names = new LinkedHashSet<>();
        if (request.partyName() != null && !request.partyName().isBlank()) {
            names.add(request.partyName().trim());
        }
        if (request.companyName() != null && !request.companyName().isBlank()) {
            names.add(request.companyName().trim());
        }
        return List.copyOf(names);
    }

    private static List<String> extractCountries(ScreeningRequest request) {
        Set<String> countries = new LinkedHashSet<>();
        addCountry(countries, request.shippingCountry());
        addCountry(countries, request.billingCountry());
        return List.copyOf(countries);
    }

    private static void addCountry(Set<String> target, String raw) {
        if (raw != null && !raw.isBlank()) {
            String upper = raw.trim().toUpperCase(Locale.ROOT);
            if (upper.length() == 2) {
                target.add(upper);
            }
        }
    }

    private static List<Integer> extractBirthYears(ScreeningRequest request) {
        Set<Integer> years = new LinkedHashSet<>();
        if (request.birthYear() != null) {
            years.add(request.birthYear());
        }
        if (request.birthDate() != null && !request.birthDate().isBlank()) {
            Matcher m = YEAR_PATTERN.matcher(request.birthDate().trim());
            if (m.find()) {
                years.add(Integer.parseInt(m.group(1)));
            }
        }
        return List.copyOf(years);
    }

    private static List<String> extractNormalizedIds(ScreeningRequest request) {
        Set<String> ids = new LinkedHashSet<>();
        for (String raw : request.idNumbers()) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String norm = NON_ALNUM.matcher(LATIN_ASCII.transliterate(raw).toUpperCase(Locale.ROOT)).replaceAll("");
            if (!norm.isEmpty()) {
                ids.add(norm);
                if (norm.startsWith("IMO") && norm.length() == 10
                        && norm.substring(3).chars().allMatch(Character::isDigit)) {
                    ids.add(norm.substring(3));
                }
            }
        }
        return List.copyOf(ids);
    }

    private record SemanticHit(RecalledCandidate candidate, double cosine, String matchedName) {}
}
