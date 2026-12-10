package com.sanctions.domain.spi;

import com.sanctions.domain.compliance.WhitelistEntry;
import java.util.Optional;
import java.util.UUID;

public interface WhitelistPort {
    Optional<WhitelistEntry> findValidEntry(UUID merchantId, String partyFingerprintHash, String matchedCanonicalId);
}
