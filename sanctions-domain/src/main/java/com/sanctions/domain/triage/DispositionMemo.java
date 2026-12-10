package com.sanctions.domain.triage;

import java.io.Serializable;
import java.util.List;

public record DispositionMemo(
        RecommendedAction recommendedAction,
        double confidenceScore,
        String summaryRationale,
        List<CitedEvidence> citedEvidence,
        List<String> missingIdentifiers
) implements Serializable {
    public DispositionMemo {
        citedEvidence = citedEvidence == null ? List.of() : List.copyOf(citedEvidence);
        missingIdentifiers = missingIdentifiers == null ? List.of() : List.copyOf(missingIdentifiers);
    }
}
