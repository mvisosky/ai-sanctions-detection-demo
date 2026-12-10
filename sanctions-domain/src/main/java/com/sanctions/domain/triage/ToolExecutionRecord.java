package com.sanctions.domain.triage;

import java.io.Serializable;

public record ToolExecutionRecord(
        String toolCallId,
        String toolName,
        ToolExecutionStatus status,
        long durationMs,
        String payloadJson,
        String errorMessage
) implements Serializable {}
