package com.sanctions.domain.compliance;

import java.time.Instant;
import java.util.UUID;

public record WhitelistEntry(
        UUID whitelistId,
        UUID merchantId,
        String partyFingerprintHash,
        String matchedCanonicalId,
        String datasetVersionId,
        UUID approvedDispositionId,
        Instant createdAt,
        Instant invalidatedAt,
        String invalidationReason
) {
    public boolean isValid() {
        return invalidatedAt == null;
    }
}
