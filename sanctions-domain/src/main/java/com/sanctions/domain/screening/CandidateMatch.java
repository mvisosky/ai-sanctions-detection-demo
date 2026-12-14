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
        List<ScoreAdjustment> adjustments,
        List<NameMatchEvidence> nameEvidence
) implements Serializable {
    public CandidateMatch {
        adjustments = adjustments == null ? List.of() : List.copyOf(adjustments);
        nameEvidence = nameEvidence == null ? List.of() : List.copyOf(nameEvidence);
    }

    /** Constructor without name evidence, kept for callers that predate token-level matching. */
    public CandidateMatch(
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
    ) {
        this(entity, finalScore, nameSimilarity, jaroWinkler, tokenSetRatio, phoneticOverlap,
                hardIdMatch, corroboratedWeakAlias, matchedAlias, adjustments, List.of());
    }
}
