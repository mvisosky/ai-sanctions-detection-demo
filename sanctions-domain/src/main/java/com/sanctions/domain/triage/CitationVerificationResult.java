package com.sanctions.domain.triage;

import java.io.Serializable;
import java.util.List;

public record CitationVerificationResult(
        boolean valid,
        List<String> errors
) implements Serializable {
    public CitationVerificationResult {
        errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public static CitationVerificationResult passed() {
        return new CitationVerificationResult(true, List.of());
    }

    public static CitationVerificationResult failed(List<String> errors) {
        return new CitationVerificationResult(false, errors);
    }
}
