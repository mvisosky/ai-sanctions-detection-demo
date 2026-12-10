package com.sanctions.screening.recall;

import com.ibm.icu.text.Transliterator;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.spi.SanctionEntityLookupPort;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Stage 1 OpenSearch high-recall client querying {@code sanctions_entities_live}.
 * <ul>
 *   <li>{@code size: 75}</li>
 *   <li>{@code filter: active_sanction=true}</li>
 *   <li>{@code must: multi_match} ({@code best_fields}, {@code minimum_should_match: "75%"}) over
 *       {@code strong_names^4.0}, {@code strong_names.phonetic^2.0}, {@code strong_names.ngram^1.0}</li>
 *   <li>Soft {@code should} boosters: {@code countries^1.5}, {@code birth_years^2.0}, {@code id_numbers^10.0}</li>
 * </ul>
 */
@Component
public class OpenSearchRecallClient implements CandidateRecallPort, SanctionEntityLookupPort {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchRecallClient.class);

    public static final String DEFAULT_LIVE_ALIAS = "sanctions_entities_live";
    public static final int DEFAULT_RECALL_SIZE = 75;
    public static final String MINIMUM_SHOULD_MATCH = "75%";

    public static final float COUNTRY_BOOST = 1.5f;
    public static final float BIRTH_YEAR_BOOST = 2.0f;
    public static final float ID_NUMBER_BOOST = 10.0f;

    public static final List<String> STRONG_NAME_FIELDS = List.of(
            "strong_names^4.0",
            "strong_names.phonetic^2.0",
            "strong_names.ngram^1.0"
    );

    private static final Transliterator LATIN_ASCII = Transliterator.getInstance("Any-Latin; Latin-ASCII");
    private static final Pattern NON_ALNUM = Pattern.compile("[^A-Z0-9]");
    private static final Pattern YEAR_PATTERN = Pattern.compile("^(\\d{4})\\b");

    private final OpenSearchClient openSearchClient;
    private final String liveAlias;
    private final int recallSize;

    @Autowired
    public OpenSearchRecallClient(
            OpenSearchClient openSearchClient,
            @Value("${sanctions.opensearch.live-alias:sanctions_entities_live}") String liveAlias
    ) {
        this(openSearchClient, liveAlias, DEFAULT_RECALL_SIZE);
    }

    public OpenSearchRecallClient(OpenSearchClient openSearchClient, String liveAlias, int recallSize) {
        this.openSearchClient = Objects.requireNonNull(openSearchClient, "openSearchClient must not be null");
        this.liveAlias = (liveAlias == null || liveAlias.isBlank()) ? DEFAULT_LIVE_ALIAS : liveAlias.trim();
        this.recallSize = recallSize > 0 ? recallSize : DEFAULT_RECALL_SIZE;
    }

    @Override
    public List<SanctionedEntityDocument> recallCandidates(ScreeningRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        List<String> queryNames = extractQueryNames(request);
        List<String> normalizedIds = extractNormalizedIds(request);
        if (queryNames.isEmpty() && normalizedIds.isEmpty()) {
            return List.of();
        }

        SearchRequest searchRequest = buildRecallSearchRequest(request);
        try {
            SearchResponse<SanctionedEntityDocument> response =
                    openSearchClient.search(searchRequest, SanctionedEntityDocument.class);
            List<SanctionedEntityDocument> results = new ArrayList<>(response.hits().hits().size());
            for (Hit<SanctionedEntityDocument> hit : response.hits().hits()) {
                if (hit.source() != null) {
                    results.add(hit.source());
                }
            }
            return results;
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "OpenSearch Stage 1 recall query failed against alias " + liveAlias, ex);
        }
    }

    @Override
    public Optional<SanctionedEntityDocument> findByEntityId(String entityId) {
        if (entityId == null || entityId.isBlank()) {
            return Optional.empty();
        }
        try {
            GetResponse<SanctionedEntityDocument> response = openSearchClient.get(
                    g -> g.index(liveAlias).id(entityId.trim()),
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
     * Builds the exact OpenSearch Stage 1 {@link SearchRequest} for inspection and execution.
     */
    public SearchRequest buildRecallSearchRequest(ScreeningRequest request) {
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

        // Mandatory must: multi_match over strong_names^4.0, phonetic^2.0, ngram^1.0
        if (queryNames.size() == 1) {
            String singleQuery = queryNames.getFirst();
            boolBuilder.must(buildNameMultiMatchQuery(singleQuery));
        } else if (queryNames.size() > 1) {
            BoolQuery.Builder multiNameOr = new BoolQuery.Builder().minimumShouldMatch("1");
            for (String qn : queryNames) {
                multiNameOr.should(buildNameMultiMatchQuery(qn));
            }
            boolBuilder.must(Query.of(q -> q.bool(multiNameOr.build())));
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
                .query(q -> q.bool(boolBuilder.build()))
                .build();
    }

    private Query buildNameMultiMatchQuery(String rawName) {
        String transliterated = LATIN_ASCII.transliterate(rawName).trim();
        String effectiveQuery = transliterated.isEmpty() ? rawName.trim() : transliterated;
        return Query.of(q -> q.multiMatch(mm -> mm
                .query(effectiveQuery)
                .type(TextQueryType.BestFields)
                .fields(STRONG_NAME_FIELDS)
                .minimumShouldMatch(MINIMUM_SHOULD_MATCH)
        ));
    }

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
}
