package com.sanctions.persistence.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Shared PostgreSQL JDBC mapping helpers for {@code TIMESTAMPTZ}, {@code UUID},
 * {@code TEXT[]}, and {@code JSONB} conversions across {@code JdbcClient} repositories.
 */
public final class PgJdbcSupport {

    private PgJdbcSupport() {}

    public static OffsetDateTime toOffsetDateTime(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    public static Instant getInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime odt = rs.getObject(column, OffsetDateTime.class);
        return odt == null ? null : odt.toInstant();
    }

    public static UUID getUuid(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, UUID.class);
    }

    public static List<String> getStringList(ResultSet rs, String column) throws SQLException {
        Array sqlArray = rs.getArray(column);
        if (sqlArray == null) {
            return List.of();
        }
        try {
            Object raw = sqlArray.getArray();
            if (raw instanceof String[] strings) {
                return Arrays.asList(strings);
            }
            if (raw instanceof Object[] objects) {
                return Arrays.stream(objects)
                        .map(o -> o == null ? null : o.toString())
                        .toList();
            }
            return List.of();
        } finally {
            sqlArray.free();
        }
    }

    public static String toJson(ObjectMapper objectMapper, Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize object to JSONB", e);
        }
    }

    public static String toJsonArray(ObjectMapper objectMapper, Collection<String> values) {
        return toJson(objectMapper, values == null ? List.of() : values);
    }

    public static <T> T fromJson(ObjectMapper objectMapper, String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize JSONB into " + type.getSimpleName(), e);
        }
    }
}
