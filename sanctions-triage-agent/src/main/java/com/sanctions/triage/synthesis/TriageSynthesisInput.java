package com.sanctions.triage.synthesis;

import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.triage.ToolExecutionRecord;
import java.util.List;

/**
 * Structured input handed to the L1 evidence synthesis stage.
 */
public record TriageSynthesisInput(
        ScreeningRequest screeningRequest,
        ScreeningResult screeningResult,
        String sanitizedBuyerXml,
        List<ToolExecutionRecord> toolLedger
) {
    public TriageSynthesisInput {
        toolLedger = toolLedger == null ? List.of() : List.copyOf(toolLedger);
    }
}
