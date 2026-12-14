package com.sanctions.domain.screening;

import java.io.Serializable;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ScreeningResult(
        UUID screeningEventId,
        String datasetVersionId,
        ScreeningStatus status,
        double topScore,
        CandidateMatch topCandidate,
        List<CandidateMatch> candidates,
        boolean sanctionedTerritoryHit,
        String sanctionedTerritoryReason,
        TransshipmentRiskLevel transshipmentRiskLevel,
        long stage1LatencyMs,
        long stage2LatencyMs,
        Instant screenedAt,
        String nameMatchingRuleset
) implements Serializable {
    public ScreeningResult {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    /** Constructor without a name-matching ruleset version (no name matching ran, or legacy caller). */
    public ScreeningResult(
            UUID screeningEventId,
            String datasetVersionId,
            ScreeningStatus status,
            double topScore,
            CandidateMatch topCandidate,
            List<CandidateMatch> candidates,
            boolean sanctionedTerritoryHit,
            String sanctionedTerritoryReason,
            TransshipmentRiskLevel transshipmentRiskLevel,
            long stage1LatencyMs,
            long stage2LatencyMs,
            Instant screenedAt
    ) {
        this(screeningEventId, datasetVersionId, status, topScore, topCandidate, candidates,
                sanctionedTerritoryHit, sanctionedTerritoryReason, transshipmentRiskLevel,
                stage1LatencyMs, stage2LatencyMs, screenedAt, null);
    }
}
