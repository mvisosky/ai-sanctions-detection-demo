package com.sanctions.etl.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Parses OpenSanctions manifest ({@code index.json}) and computes a deterministic
 * {@code dataset_version_id} in the form {@code os-YYYY-MM-DDTHHmmZ-<hash6>}.
 */
public class OpenSanctionsManifestParser {

    private static final DateTimeFormatter VERSION_TIMESTAMP_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmm'Z'").withZone(ZoneOffset.UTC);

    private final ObjectMapper objectMapper;

    public OpenSanctionsManifestParser(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public OpenSanctionsManifest parse(Path manifestPath) throws IOException {
        Objects.requireNonNull(manifestPath, "manifestPath must not be null");
        byte[] rawBytes = Files.readAllBytes(manifestPath);
        return parse(new String(rawBytes, StandardCharsets.UTF_8));
    }

    public OpenSanctionsManifest parse(InputStream inputStream) throws IOException {
        Objects.requireNonNull(inputStream, "inputStream must not be null");
        byte[] rawBytes = inputStream.readAllBytes();
        return parse(new String(rawBytes, StandardCharsets.UTF_8));
    }

    public OpenSanctionsManifest parse(String manifestJson) throws IOException {
        Objects.requireNonNull(manifestJson, "manifestJson must not be null");
        JsonNode root = objectMapper.readTree(manifestJson);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("OpenSanctions manifest must be a JSON object");
        }

        String sourceTimestamp = firstNonBlankText(root,
                "last_export", "timestamp", "last_change", "updated_at", "version");
        if (sourceTimestamp == null) {
            throw new IllegalArgumentException(
                    "OpenSanctions manifest is missing timestamp/last_export/version field");
        }

        String version = firstNonBlankText(root, "version", "last_export", "timestamp");
        long entityCount = extractEntityCount(root);
        String name = firstNonBlankText(root, "name", "title");

        String normalizedTs = formatTimestampSegment(sourceTimestamp);
        String canonicalFingerprintInput = buildCanonicalFingerprintInput(
                name, version, sourceTimestamp, entityCount, root);
        String sha256Hex = sha256Hex(canonicalFingerprintInput);
        String hash6 = sha256Hex.substring(0, 6);
        String datasetVersionId = "os-" + normalizedTs + "-" + hash6;

        return new OpenSanctionsManifest(
                datasetVersionId,
                sourceTimestamp,
                version,
                entityCount,
                sha256Hex,
                manifestJson
        );
    }

    private static String firstNonBlankText(JsonNode root, String... fieldNames) {
        for (String field : fieldNames) {
            JsonNode node = root.get(field);
            if (node != null && node.isTextual() && !node.asText().isBlank()) {
                return node.asText().trim();
            }
        }
        return null;
    }

    private static long extractEntityCount(JsonNode root) {
        JsonNode direct = root.get("entity_count");
        if (direct != null && direct.isNumber()) {
            return direct.asLong();
        }
        JsonNode targetCount = root.get("target_count");
        if (targetCount != null && targetCount.isNumber()) {
            return targetCount.asLong();
        }
        JsonNode entitiesNode = root.path("entities");
        if (entitiesNode.isObject() && entitiesNode.has("total")) {
            return entitiesNode.get("total").asLong();
        }
        return 0L;
    }

    private static String formatTimestampSegment(String rawTimestamp) {
        try {
            Instant parsed = Instant.parse(rawTimestamp);
            return VERSION_TIMESTAMP_FMT.format(parsed);
        } catch (DateTimeParseException ignored) {
            // Handle OpenSanctions compact version strings like 20261210120000-abc
            String digits = rawTimestamp.replaceAll("[^0-9]", "");
            if (digits.length() >= 12) {
                return digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-"
                        + digits.substring(6, 8) + "T" + digits.substring(8, 12) + "Z";
            }
            if (digits.length() >= 8) {
                return digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-"
                        + digits.substring(6, 8) + "T0000Z";
            }
            return rawTimestamp.replaceAll("[^A-Za-z0-9]", "").toLowerCase();
        }
    }

    private static String buildCanonicalFingerprintInput(
            String name,
            String version,
            String sourceTimestamp,
            long entityCount,
            JsonNode root
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("name=").append(name == null ? "" : name).append('\n');
        sb.append("version=").append(version == null ? "" : version).append('\n');
        sb.append("timestamp=").append(sourceTimestamp).append('\n');
        sb.append("entity_count=").append(entityCount).append('\n');

        JsonNode resources = root.get("resources");
        if (resources != null && resources.isArray()) {
            for (JsonNode res : resources) {
                String resName = res.path("name").asText("");
                String resSha1 = res.path("checksum").asText(res.path("sha1").asText(""));
                long resSize = res.path("size").asLong(0L);
                sb.append("res=").append(resName).append(':')
                        .append(resSha1).append(':').append(resSize).append('\n');
            }
        }
        return sb.toString();
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public record OpenSanctionsManifest(
            String datasetVersionId,
            String sourceTimestamp,
            String version,
            long entityCount,
            String sha256Hex,
            String rawJson
    ) {}
}
