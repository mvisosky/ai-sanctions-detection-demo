package com.sanctions.triage.synthesis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GeminiTriageModelConfigTest {

    @ParameterizedTest
    @ValueSource(strings = {"LOW", "MEDIUM", "HIGH", "XHIGH", "low", " medium ", "xhigh"})
    void buildThinkingConfigAcceptsValidGemini4LevelsWithoutBudget(String inputLevel) {
        GeminiThinkingConfig config = GeminiTriageModelConfig.buildThinkingConfig(
                TriageModelMetadata.DEFAULT_GEMINI_MODEL, inputLevel);

        assertThat(config).isNotNull();
        assertThat(config.thinkingLevel()).isEqualTo(inputLevel.trim().toUpperCase());
        assertThat(config.thinkingBudget()).isNull();
    }

    @Test
    void buildThinkingConfigReturnsNullWhenBlank() {
        assertThat(GeminiTriageModelConfig.buildThinkingConfig("gemini-4-hydrogen", null)).isNull();
        assertThat(GeminiTriageModelConfig.buildThinkingConfig("gemini-4-hydrogen", "   ")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"MINIMAL", "minimal", "NONE", "ULTRA", "1024"})
    void buildThinkingConfigRejectsUnsupportedGemini4Levels(String invalidLevel) {
        assertThatThrownBy(() -> GeminiTriageModelConfig.buildThinkingConfig("gemini-4-hydrogen", invalidLevel))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("LOW, MEDIUM, HIGH, XHIGH");
    }

    @Test
    void buildLiveAiServiceConstructsClientWithConfiguredThinkingLevel() {
        EvidenceSynthesisAiService mediumService = GeminiTriageModelConfig.buildLiveAiService(
                "test-dummy-api-key",
                "gemini-4-hydrogen",
                "MEDIUM",
                0.0,
                Duration.ofSeconds(30)
        );
        EvidenceSynthesisAiService xhighService = GeminiTriageModelConfig.buildLiveAiService(
                "test-dummy-api-key",
                "gemini-4-hydrogen",
                "XHIGH",
                0.0,
                Duration.ofSeconds(30)
        );

        assertThat(mediumService).isNotNull();
        assertThat(xhighService).isNotNull();
    }
}
