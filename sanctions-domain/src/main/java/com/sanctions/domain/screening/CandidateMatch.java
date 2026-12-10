package com.sanctions.domain.screening;

import java.io.Serializable;
import java.util.List;

public record CandidateMatch(
        SanctionedEntityDocument entity,
        double finalScore,
        double nameSimilarity,
        double jaroWinkler,
        double tokenSetRatio,
        double phoneticOverlap,
        boolean hardIdMatch,
        boolean corroboratedWeakAlias,
        String matchedAlias,
        List<ScoreAdjustment> adjustments
) implements Serializable {
    public CandidateMatch {
        adjustments = adjustments == null ? List.of() : List.copyOf(adjustments);
    }
}
