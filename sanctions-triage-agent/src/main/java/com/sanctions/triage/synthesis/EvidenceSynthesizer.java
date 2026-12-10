package com.sanctions.triage.synthesis;

import com.sanctions.domain.triage.DispositionMemo;

/**
 * Strategy interface for L1 evidence synthesis. Production wires {@link EvidenceSynthesisAiService}
 * backed by Gemini; unit tests and API-keyless environments use fail-closed or controlled implementations.
 */
@FunctionalInterface
public interface EvidenceSynthesizer {
    DispositionMemo synthesize(TriageSynthesisInput input);
}
