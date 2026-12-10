package com.sanctions.triage.verification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.PathNotFoundException;
import com.jayway.jsonpath.spi.json.JacksonJsonNodeJsonProvider;
import com.jayway.jsonpath.spi.mapper.JacksonMappingProvider;
import com.sanctions.domain.triage.CitationVerificationResult;
import com.sanctions.domain.triage.CitedEvidence;
import com.sanctions.domain.triage.DispositionMemo;
import com.sanctions.domain.triage.RecommendedAction;
import com.sanctions.domain.triage.ToolExecutionRecord;
import com.sanctions.domain.triage.ToolExecutionStatus;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Pure deterministic, zero-LLM citation verifier using Jackson {@link JsonNode} and Jayway {@link JsonPath}.
 *
 * <p>Fail-closed verification contract:
 * <ol>
 *   <li>Every {@code toolCallId} must exist in {@code toolLedger} with {@code status == OK}.</li>
 *   <li>{@code sourceJsonPath} must resolve to a valid, non-missing, non-null node in that tool's JSON payload.</li>
 *   <li>{@code exactSourceExcerpt} must be a non-empty verbatim substring of the resolved node's value.</li>
 *   <li>{@code confidenceScore} must be finite and within {@code [0.0, 1.0]}.</li>
 *   <li>{@code RECOMMEND_CLEAR} requires at least 1 contradicting evidence item ({@code contradictsSanctionMatch == true}).</li>
 *   <li>{@code hardExclusion == true} is permitted ONLY when {@code attribute.isHardExclusionAllowed()}
 *       ({@code DATE_OF_BIRTH}, {@code CORPORATE_REGISTRY}, {@code ENTITY_TYPE}).</li>
 * </ol>
 */
@Component
public class CitationVerifier {

    private final ObjectMapper objectMapper;
    private final Configuration jsonPathConfig;

    public CitationVerifier(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.jsonPathConfig = Configuration.builder()
                .jsonProvider(new JacksonJsonNodeJsonProvider(this.objectMapper))
                .mappingProvider(new JacksonMappingProvider(this.objectMapper))
                .build();
    }

    public CitationVerificationResult verify(DispositionMemo memo, List<ToolExecutionRecord> toolLedger) {
        List<String> errors = new ArrayList<>();

        if (memo == null) {
            return CitationVerificationResult.failed(List.of("DispositionMemo is null"));
        }
        if (memo.recommendedAction() == null) {
            errors.add("DispositionMemo.recommendedAction is null");
        }

        // Check 4: confidenceScore finite and in [0.0, 1.0]
        double confidence = memo.confidenceScore();
        if (!Double.isFinite(confidence) || confidence < 0.0 || confidence > 1.0) {
            errors.add("confidenceScore must be finite and within [0.0, 1.0], got: " + confidence);
        }

        Map<String, ToolExecutionRecord> ledgerById = indexToolLedger(toolLedger);
        Map<String, JsonNode> parsedPayloadCache = new HashMap<>();

        List<CitedEvidence> citedEvidence = memo.citedEvidence();
        int contradictingCount = 0;

        for (int i = 0; i < citedEvidence.size(); i++) {
            CitedEvidence item = citedEvidence.get(i);
            String prefix = "citedEvidence[" + i + "]: ";
            if (item == null) {
                errors.add(prefix + "evidence item is null");
                continue;
            }
            if (item.attribute() == null) {
                errors.add(prefix + "attribute is null");
            } else if (item.hardExclusion() && !item.attribute().isHardExclusionAllowed()) {
                // Check 6: hardExclusion restricted strictly to DATE_OF_BIRTH, CORPORATE_REGISTRY, ENTITY_TYPE
                errors.add(prefix + "hardExclusion=true is forbidden for attribute " + item.attribute()
                        + " (allowed only for DATE_OF_BIRTH, CORPORATE_REGISTRY, ENTITY_TYPE)");
            }

            if (item.contradictsSanctionMatch()) {
                contradictingCount++;
            }

            // Check 1: toolCallId exists in toolLedger AND status == OK
            String toolCallId = item.toolCallId();
            if (toolCallId == null || toolCallId.isBlank()) {
                errors.add(prefix + "toolCallId is blank");
                continue;
            }
            ToolExecutionRecord toolRecord = ledgerById.get(toolCallId);
            if (toolRecord == null) {
                errors.add(prefix + "toolCallId '" + toolCallId + "' does not exist in toolLedger");
                continue;
            }
            if (toolRecord.status() != ToolExecutionStatus.OK) {
                errors.add(prefix + "toolCallId '" + toolCallId + "' has non-OK status " + toolRecord.status());
                continue;
            }
            if (toolRecord.payloadJson() == null || toolRecord.payloadJson().isBlank()) {
                errors.add(prefix + "toolCallId '" + toolCallId + "' has empty payloadJson");
                continue;
            }

            // Parse and cache tool payload JSON
            JsonNode payloadNode;
            try {
                payloadNode = parsedPayloadCache.computeIfAbsent(toolCallId, id -> parseJsonUnchecked(toolRecord.payloadJson()));
            } catch (RuntimeException ex) {
                errors.add(prefix + "toolCallId '" + toolCallId + "' payloadJson is not valid JSON: " + ex.getMessage());
                continue;
            }

            // Check 2: sourceJsonPath resolves to a valid non-missing node
            String sourcePath = item.sourceJsonPath();
            if (sourcePath == null || sourcePath.isBlank() || !sourcePath.trim().startsWith("$")) {
                errors.add(prefix + "sourceJsonPath must be a valid JsonPath starting with '$', got: " + sourcePath);
                continue;
            }

            JsonNode resolvedNode;
            try {
                Object rawResolved = JsonPath.using(jsonPathConfig)
                        .parse(payloadNode)
                        .read(sourcePath.trim());
                resolvedNode = rawResolved instanceof JsonNode jn
                        ? jn
                        : objectMapper.valueToTree(rawResolved);
            } catch (InvalidPathException | IllegalArgumentException ex) {
                errors.add(prefix + "sourceJsonPath '" + sourcePath + "' failed to resolve in toolCallId '"
                        + toolCallId + "': " + ex.getMessage());
                continue;
            }

            if (resolvedNode == null || resolvedNode.isMissingNode() || resolvedNode.isNull()) {
                errors.add(prefix + "sourceJsonPath '" + sourcePath + "' resolved to missing/null node in toolCallId '"
                        + toolCallId + "'");
                continue;
            }
            if (resolvedNode.isArray() && resolvedNode.isEmpty()) {
                errors.add(prefix + "sourceJsonPath '" + sourcePath + "' resolved to empty array in toolCallId '"
                        + toolCallId + "'");
                continue;
            }

            // Check 3: exactSourceExcerpt is a non-empty verbatim substring of the resolved node's value
            String excerpt = item.exactSourceExcerpt();
            if (excerpt == null || excerpt.isBlank()) {
                errors.add(prefix + "exactSourceExcerpt is empty or blank");
                continue;
            }
            if (!matchesVerbatimSubstring(resolvedNode, excerpt)) {
                errors.add(prefix + "exactSourceExcerpt '" + excerpt
                        + "' is not a verbatim substring of resolved node at '" + sourcePath
                        + "' in toolCallId '" + toolCallId + "'");
            }
        }

        // Check 5: RECOMMEND_CLEAR requires at least 1 contradicting evidence item
        if (memo.recommendedAction() == RecommendedAction.RECOMMEND_CLEAR && contradictingCount == 0) {
            errors.add("RECOMMEND_CLEAR requires at least 1 citedEvidence item with contradictsSanctionMatch=true");
        }

        return errors.isEmpty()
                ? CitationVerificationResult.passed()
                : CitationVerificationResult.failed(errors);
    }

    private JsonNode parseJsonUnchecked(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private static Map<String, ToolExecutionRecord> indexToolLedger(List<ToolExecutionRecord> toolLedger) {
        Map<String, ToolExecutionRecord> map = new HashMap<>();
        if (toolLedger != null) {
            for (ToolExecutionRecord record : toolLedger) {
                if (record != null && record.toolCallId() != null) {
                    map.put(record.toolCallId(), record);
                }
            }
        }
        return map;
    }

    private static boolean matchesVerbatimSubstring(JsonNode resolvedNode, String excerpt) {
        if (resolvedNode.isValueNode()) {
            return resolvedNode.asText().contains(excerpt);
        }
        if (resolvedNode.isArray()) {
            for (JsonNode element : resolvedNode) {
                if (element != null && !element.isNull() && matchesVerbatimSubstring(element, excerpt)) {
                    return true;
                }
            }
            return resolvedNode.toString().contains(excerpt);
        }
        return resolvedNode.toString().contains(excerpt);
    }
}
