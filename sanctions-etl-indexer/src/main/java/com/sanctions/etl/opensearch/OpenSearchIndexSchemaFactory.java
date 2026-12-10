package com.sanctions.etl.opensearch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Builds deterministic OpenSearch index names, analysis settings, and {@code dynamic: "strict"}
 * mappings for {@code sanctions_entities_<dataset_version_id>}.
 */
public class OpenSearchIndexSchemaFactory {

    public static final String INDEX_PREFIX = "sanctions_entities_";
    public static final String LIVE_ALIAS = "sanctions_entities_live";

    public static final String ANALYZER_EXACT = "name_exact_analyzer";
    public static final String ANALYZER_PHONETIC = "name_phonetic_analyzer";
    public static final String ANALYZER_NGRAM = "name_ngram_analyzer";

    private final ObjectMapper objectMapper;

    public OpenSearchIndexSchemaFactory(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    /**
     * Converts a {@code dataset_version_id} into a valid lowercase OpenSearch physical index name.
     */
    public String physicalIndexName(String datasetVersionId) {
        if (datasetVersionId == null || datasetVersionId.isBlank()) {
            throw new IllegalArgumentException("datasetVersionId must not be blank");
        }
        String sanitized = datasetVersionId.trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]", "_");
        return INDEX_PREFIX + sanitized;
    }

    /**
     * Builds the complete index creation body with bulk-load-optimized settings
     * ({@code refresh_interval: "-1"}, {@code number_of_replicas: 0}) and {@code dynamic: "strict"} mappings.
     */
    public Map<String, Object> buildIndexSchemaMap(int numberOfShards) {
        if (numberOfShards < 1) {
            throw new IllegalArgumentException("numberOfShards must be >= 1");
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("settings", buildSettings(numberOfShards));
        root.put("mappings", buildMappings());
        return root;
    }

    public String buildIndexSchemaJson(int numberOfShards) {
        try {
            return objectMapper.writeValueAsString(buildIndexSchemaMap(numberOfShards));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed serializing OpenSearch index schema JSON", e);
        }
    }

    private Map<String, Object> buildSettings(int numberOfShards) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("double_metaphone_filter", Map.of(
                "type", "phonetic",
                "encoder", "double_metaphone",
                "replace", false
        ));
        filters.put("name_ngram_filter", Map.of(
                "type", "ngram",
                "min_gram", 3,
                "max_gram", 4
        ));

        Map<String, Object> analyzers = new LinkedHashMap<>();
        analyzers.put(ANALYZER_EXACT, Map.of(
                "type", "custom",
                "tokenizer", "icu_tokenizer",
                "filter", List.of("icu_folding", "lowercase")
        ));
        analyzers.put(ANALYZER_PHONETIC, Map.of(
                "type", "custom",
                "tokenizer", "icu_tokenizer",
                "filter", List.of("icu_folding", "lowercase", "double_metaphone_filter")
        ));
        analyzers.put(ANALYZER_NGRAM, Map.of(
                "type", "custom",
                "tokenizer", "icu_tokenizer",
                "filter", List.of("icu_folding", "lowercase", "name_ngram_filter")
        ));

        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("filter", filters);
        analysis.put("analyzer", analyzers);

        Map<String, Object> indexSettings = new LinkedHashMap<>();
        indexSettings.put("number_of_shards", numberOfShards);
        indexSettings.put("number_of_replicas", 0);
        indexSettings.put("refresh_interval", "-1");
        indexSettings.put("max_ngram_diff", 2);
        indexSettings.put("analysis", analysis);

        return Map.of("index", indexSettings);
    }

    private Map<String, Object> buildMappings() {
        Map<String, Object> strongNameSubFields = new LinkedHashMap<>();
        strongNameSubFields.put("phonetic", Map.of(
                "type", "text",
                "analyzer", ANALYZER_PHONETIC
        ));
        strongNameSubFields.put("ngram", Map.of(
                "type", "text",
                "analyzer", ANALYZER_NGRAM,
                "search_analyzer", ANALYZER_EXACT
        ));
        strongNameSubFields.put("keyword", Map.of(
                "type", "keyword",
                "ignore_above", 256
        ));

        Map<String, Object> strongNamesField = new LinkedHashMap<>();
        strongNamesField.put("type", "text");
        strongNamesField.put("analyzer", ANALYZER_EXACT);
        strongNamesField.put("fields", strongNameSubFields);

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("entity_id", Map.of("type", "keyword"));
        properties.put("canonical_id", Map.of("type", "keyword"));
        properties.put("content_hash", Map.of("type", "keyword"));
        properties.put("schema_type", Map.of("type", "keyword"));
        properties.put("program_tier", Map.of("type", "keyword"));
        properties.put("active_sanction", Map.of("type", "boolean"));
        properties.put("strong_names", strongNamesField);
        properties.put("weak_aliases", Map.of("type", "keyword", "index", false));
        properties.put("legal_forms", Map.of("type", "keyword"));
        properties.put("countries", Map.of("type", "keyword"));
        properties.put("birth_dates", Map.of("type", "keyword"));
        properties.put("birth_years", Map.of("type", "integer"));
        properties.put("id_numbers", Map.of("type", "keyword"));
        properties.put("sanction_programs", Map.of("type", "keyword"));

        Map<String, Object> mappings = new LinkedHashMap<>();
        mappings.put("dynamic", "strict");
        mappings.put("properties", properties);
        return mappings;
    }
}
