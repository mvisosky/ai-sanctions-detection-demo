package com.sanctions.triage.graph;

import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

/**
 * Input alert context handed to {@link SanctionsTriageGraph} when a held screening alert enters L1 triage.
 */
public record TriageAlertContext(
        UUID triageRunId,
        ScreeningRequest screeningRequest,
        ScreeningResult screeningResult,
        String partyFingerprintHash,
        int priorRfiAttempts,
        String fulfillmentHoldId,
        Instant startedAt
) implements Serializable {
    public TriageAlertContext {
        triageRunId = triageRunId == null ? UUID.randomUUID() : triageRunId;
        priorRfiAttempts = Math.max(0, priorRfiAttempts);
        startedAt = startedAt == null ? Instant.now() : startedAt;
    }

    public static TriageAlertContext of(ScreeningRequest request, ScreeningResult result) {
        return new TriageAlertContext(
                UUID.randomUUID(),
                request,
                result,
                null,
                0,
                null,
                Instant.now()
        );
    }
}
