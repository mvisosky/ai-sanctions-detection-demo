package com.sanctions.domain.triage;

public record ToolExecutionRecord(
        String toolCallId,
        String toolName,
        ToolExecutionStatus status,
        long durationMs,
        String payloadJson,
        String errorMessage
) {}
