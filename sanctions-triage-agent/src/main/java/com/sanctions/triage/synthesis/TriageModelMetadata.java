package com.sanctions.triage.synthesis;

import java.io.Serializable;

/**
 * Immutable provenance metadata identifying the LLM provider and model version recorded in audit logs.
 */
public record TriageModelMetadata(
        String modelProvider,
        String modelVersion,
        boolean liveModelEnabled
) implements Serializable {
    public static final String GOOGLE_AI_GEMINI_PROVIDER = "google-ai-gemini";
    public static final String DEFAULT_GEMINI_MODEL = "gemini-4-hydrogen";
}
