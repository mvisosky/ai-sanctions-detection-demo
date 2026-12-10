package com.sanctions.triage.synthesis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.triage.DispositionMemo;
import com.sanctions.domain.triage.RecommendedAction;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.service.AiServices;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configures {@link GoogleAiGeminiChatModel} with {@code gemini-4-hydrogen} (Gemini 4 Hydrogen),
 * configurable {@code thinking_level} ({@code LOW}, {@code MEDIUM}, {@code HIGH} [default], {@code XHIGH}),
 * and JSON Schema Structured Outputs, plus a fail-closed disabled mode when {@code GEMINI_API_KEY}
 * is unset (e.g. unit tests or offline local dev).
 *
 * <p>Note: {@code gemini-4-hydrogen} ignores custom sampling parameters ({@code temperature},
 * {@code top_p}, {@code top_k}) and rejects {@code MINIMAL} or custom {@code thinking_budget} with HTTP 400.
 * Accordingly, {@code thinkingBudget} is never set for Gemini 4 models and {@code temperature} is only sent
 * when explicitly overridden to a legacy Gemini 2/3 model.
 */
@Configuration
public class GeminiTriageModelConfig {

    private static final Logger log = LoggerFactory.getLogger(GeminiTriageModelConfig.class);

    public static final String DEFAULT_THINKING_LEVEL = "HIGH";

    private static final Set<String> GEMINI_4_ALLOWED_THINKING_LEVELS = Set.of(
            "LOW", "MEDIUM", "HIGH", "XHIGH"
    );
    private static final Set<String> GENERAL_ALLOWED_THINKING_LEVELS = Set.of(
            "MINIMAL", "LOW", "MEDIUM", "HIGH", "XHIGH"
    );

    @Bean
    @ConditionalOnMissingBean(TriageModelMetadata.class)
    public TriageModelMetadata triageModelMetadata(
            @Value("${sanctions.triage.gemini.api-key:${sanctions.gemini.api-key:${GEMINI_API_KEY:}}}") String apiKey,
            @Value("${sanctions.triage.gemini.model-name:${sanctions.gemini.model-name:${GEMINI_MODEL_NAME:gemini-4-hydrogen}}}") String modelName,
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
            @Value("${sanctions.triage.gemini.api-key:${sanctions.gemini.api-key:${GEMINI_API_KEY:}}}") String apiKey,
            @Value("${sanctions.triage.gemini.model-name:${sanctions.gemini.model-name:${GEMINI_MODEL_NAME:gemini-4-hydrogen}}}") String modelName,
            @Value("${sanctions.triage.gemini.thinking-level:${sanctions.gemini.thinking-level:${GEMINI_THINKING_LEVEL:HIGH}}}") String thinkingLevel,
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
                thinkingLevel,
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
        return buildLiveAiService(apiKey, modelName, DEFAULT_THINKING_LEVEL, temperature, timeout);
    }

    /**
     * Static factory configuring Gemini with an explicit {@code thinkingLevel} ({@code LOW}, {@code MEDIUM},
     * {@code HIGH}, or {@code XHIGH} for Gemini 4 Hydrogen).
     */
    public static EvidenceSynthesisAiService buildLiveAiService(
            String apiKey,
            String modelName,
            String thinkingLevel,
            double temperature,
            Duration timeout
    ) {
        var builder = GoogleAiGeminiChatModel.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .timeout(timeout)
                .responseFormat(ResponseFormat.JSON);

        GeminiThinkingConfig thinkingConfig = buildThinkingConfig(modelName, thinkingLevel);
        if (thinkingConfig != null) {
            builder.thinkingConfig(thinkingConfig);
        }

        // Gemini 4 Hydrogen ignores user sampling parameters (temperature/top_p/top_k) server-side;
        // only attach temperature when explicitly targeting legacy Gemini 2/3 models.
        if (!isGemini4Model(modelName)) {
            builder.temperature(temperature);
        }
        ChatModel chatModel = builder.build();

        return AiServices.builder(EvidenceSynthesisAiService.class)
                .chatModel(chatModel)
                .build();
    }

    /**
     * Builds a validated {@link GeminiThinkingConfig} using {@code thinkingLevel} only (never setting
     * {@code thinkingBudget}, which Gemini 4 Hydrogen rejects with HTTP 400).
     *
     * @return {@code null} when {@code thinkingLevel} is null or blank (defers to the API server default)
     */
    public static GeminiThinkingConfig buildThinkingConfig(String modelName, String thinkingLevel) {
        if (thinkingLevel == null || thinkingLevel.isBlank()) {
            return null;
        }
        String normalized = thinkingLevel.trim().toUpperCase(Locale.ROOT);
        if (isGemini4Model(modelName)) {
            if (!GEMINI_4_ALLOWED_THINKING_LEVELS.contains(normalized)) {
                throw new IllegalArgumentException(
                        "Invalid thinking_level '" + thinkingLevel + "' for " + modelName
                                + ". Supported values for Gemini 4 Hydrogen are: LOW, MEDIUM, HIGH, XHIGH "
                                + "(MINIMAL and custom thinking_budget are rejected by the API).");
            }
        } else if (!GENERAL_ALLOWED_THINKING_LEVELS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "Invalid thinking_level '" + thinkingLevel + "'. Supported values are: "
                            + GENERAL_ALLOWED_THINKING_LEVELS);
        }

        return GeminiThinkingConfig.builder()
                .thinkingLevel(normalized)
                .build();
    }

    static boolean isGemini4Model(String modelName) {
        return modelName == null || modelName.trim().toLowerCase(Locale.ROOT).startsWith("gemini-4");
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
