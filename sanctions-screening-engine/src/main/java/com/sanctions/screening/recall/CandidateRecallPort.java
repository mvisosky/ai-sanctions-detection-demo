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
}
