package com.sanctions.screening.recall;

import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import java.util.List;

/**
 * Stage 1 candidate recall port returning top-K candidate sanctioned entities
 * prior to deterministic Stage 2 scoring.
 */
@FunctionalInterface
public interface CandidateRecallPort {

    List<SanctionedEntityDocument> recallCandidates(ScreeningRequest request);

    /**
     * Recalls candidates together with recall-side signals (derived name variants, embedding
     * similarity). The default wraps {@link #recallCandidates} with no signals, so a simple
     * implementation only has to provide that one method.
     */
    default List<RecalledCandidate> recallWithSignals(ScreeningRequest request) {
        return recallCandidates(request).stream().map(RecalledCandidate::of).toList();
    }
}
