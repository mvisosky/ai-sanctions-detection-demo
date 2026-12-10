package com.sanctions.etl.source;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Streaming NDJSON record representing a FollowTheMoney (FtM) entity line
 * from OpenSanctions {@code entities.ftm.json}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FtMEntityRecord(
        @JsonProperty("id") String id,
        @JsonProperty("caption") String caption,
        @JsonProperty("schema") String schema,
        @JsonProperty("referents") List<String> referents,
        @JsonProperty("datasets") List<String> datasets,
        @JsonProperty("properties") Map<String, List<String>> properties,
        @JsonProperty("target") Boolean target,
        @JsonProperty("first_seen") String firstSeen,
        @JsonProperty("last_seen") String lastSeen,
        @JsonProperty("last_change") String lastChange
) {
    public FtMEntityRecord {
        referents = referents == null ? List.of() : List.copyOf(referents);
        datasets = datasets == null ? List.of() : List.copyOf(datasets);
        properties = properties == null ? Map.of() : Collections.unmodifiableMap(properties);
    }

    public List<String> propertyValues(String propertyName) {
        List<String> values = properties.get(propertyName);
        return values == null ? List.of() : values;
    }

    public String firstProperty(String propertyName) {
        List<String> values = propertyValues(propertyName);
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    /**
     * In OpenSanctions deduplicated FtM exports, {@code id} is the canonical cluster identifier.
     */
    public String canonicalId() {
        return id;
    }
}
