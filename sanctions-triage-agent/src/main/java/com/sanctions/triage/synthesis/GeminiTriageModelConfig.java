package com.sanctions.triage.synthesis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.triage.DispositionMemo;
import com.sanctions.domain.triage.RecommendedAction;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.service.AiServices;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configures {@link GoogleAiGeminiChatModel} with {@code gemini-2.5-pro}, {@code temperature = 0.0},
 * and JSON Schema Structured Outputs, plus a fail-closed disabled mode when {@code GEMINI_API_KEY}
 * is unset (e.g. unit tests or offline local dev).
 */
@Configuration
public class GeminiTriageModelConfig {

    private static final Logger log = LoggerFactory.getLogger(GeminiTriageModelConfig.class);

    @Bean
    @ConditionalOnMissingBean(TriageModelMetadata.class)
    public TriageModelMetadata triageModelMetadata(
            @Value("${sanctions.triage.gemini.api-key:${GEMINI_API_KEY:}}") String apiKey,
            @Value("${sanctions.triage.gemini.model-name:gemini-2.5-pro}") String modelName,
            @Value("${sanctions.triage.gemini.enabled:true}") boolean enabled
    ) {
        boolean live = enabled && apiKey != null && !apiKey.isBlank();
        return new TriageModelMetadata(
                TriageModelMetadata.GOOGLE_AI_GEMINI_PROVIDER,
                modelName,
                live
        );
    }

    @Bean
    @ConditionalOnMissingBean(EvidenceSynthesizer.class)
    public EvidenceSynthesizer evidenceSynthesizer(
            ObjectMapper objectMapper,
            @Value("${sanctions.triage.gemini.api-key:${GEMINI_API_KEY:}}") String apiKey,
            @Value("${sanctions.triage.gemini.model-name:gemini-2.5-pro}") String modelName,
            @Value("${sanctions.triage.gemini.temperature:0.0}") double temperature,
            @Value("${sanctions.triage.gemini.timeout-seconds:30}") int timeoutSeconds,
            @Value("${sanctions.triage.gemini.enabled:true}") boolean enabled
    ) {
        if (!enabled || apiKey == null || apiKey.isBlank()) {
            log.warn("Gemini triage model disabled or API key unset; registering fail-closed fallback synthesizer.");
            return failClosedFallbackSynthesizer();
        }
        EvidenceSynthesisAiService aiService = buildLiveAiService(
                apiKey,
                modelName,
                temperature,
                Duration.ofSeconds(timeoutSeconds)
        );
        return createLangChain4jSynthesizer(aiService, objectMapper);
    }

    /**
     * Static factory usable by integration tests and the nightly {@code @Tag("llm-eval")} harness.
     */
    public static EvidenceSynthesisAiService buildLiveAiService(
            String apiKey,
            String modelName,
            double temperature,
            Duration timeout
    ) {
        ChatModel chatModel = GoogleAiGeminiChatModel.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .temperature(temperature)
                .timeout(timeout)
                .responseFormat(ResponseFormat.JSON)
                .build();

        return AiServices.builder(EvidenceSynthesisAiService.class)
                .chatModel(chatModel)
                .build();
    }

    public static EvidenceSynthesizer createLangChain4jSynthesizer(
            EvidenceSynthesisAiService aiService,
            ObjectMapper objectMapper
    ) {
        return input -> {
            String alertMetadataJson = serializeAlertMetadata(input.screeningResult(), objectMapper);
            String toolLedgerJson = serializeToolLedger(input.toolLedger(), objectMapper);
            TriageMemoSchema.DispositionMemoPayload payload = aiService.synthesize(
                    alertMetadataJson,
                    input.sanitizedBuyerXml(),
                    toolLedgerJson
            );
            if (payload == null) {
                throw new IllegalStateException("Gemini EvidenceSynthesisAiService returned null payload");
            }
            return payload.toDomain();
        };
    }

    public static EvidenceSynthesizer failClosedFallbackSynthesizer() {
        return input -> new DispositionMemo(
                RecommendedAction.ESCALATE_L2,
                0.0,
                "Gemini triage synthesis unavailable (API key unset or disabled); failing closed to L2 compliance review.",
                List.of(),
                List.of()
        );
    }

    private static String serializeAlertMetadata(ScreeningResult result, ObjectMapper objectMapper) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (result != null) {
            metadata.put("screeningEventId", result.screeningEventId());
            metadata.put("datasetVersionId", result.datasetVersionId());
            metadata.put("status", result.status());
            metadata.put("topScore", result.topScore());
            metadata.put("sanctionedTerritoryHit", result.sanctionedTerritoryHit());
            metadata.put("sanctionedTerritoryReason", result.sanctionedTerritoryReason());
            metadata.put("transshipmentRiskLevel", result.transshipmentRiskLevel());
            CandidateMatch top = result.topCandidate();
            if (top != null) {
                Map<String, Object> candidateSummary = new LinkedHashMap<>();
                candidateSummary.put("finalScore", top.finalScore());
                candidateSummary.put("nameSimilarity", top.nameSimilarity());
                candidateSummary.put("hardIdMatch", top.hardIdMatch());
                candidateSummary.put("corroboratedWeakAlias", top.corroboratedWeakAlias());
                if (top.entity() != null) {
                    candidateSummary.put("entityId", top.entity().entityId());
                    candidateSummary.put("canonicalId", top.entity().canonicalId());
                    candidateSummary.put("schemaType", top.entity().schemaType());
                    candidateSummary.put("programTier", top.entity().programTier());
                }
                metadata.put("topCandidate", candidateSummary);
            }
        }
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize alert metadata", e);
        }
    }

    private static String serializeToolLedger(Object toolLedger, ObjectMapper objectMapper) {
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(toolLedger);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize tool ledger", e);
        }
    }
}
