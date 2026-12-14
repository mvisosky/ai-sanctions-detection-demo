package com.sanctions.matching.score;

import com.sanctions.domain.screening.NameMatchEvidence;
import java.util.List;

/**
 * Outcome of aligning a screened name with one listed name.
 *
 * @param score     aligned name similarity in {@code [0, 1]}
 * @param anchored  whether at least one distinctive token matched exactly, as a spelling variant, or
 *                  by a strong fuzzy match; unanchored scores are capped
 * @param evidence  the matched token pairs, strongest first
 */
public record AlignmentResult(double score, boolean anchored, List<NameMatchEvidence> evidence) {

    public static final AlignmentResult NONE = new AlignmentResult(0.0, false, List.of());

    public AlignmentResult {
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
    }
}
