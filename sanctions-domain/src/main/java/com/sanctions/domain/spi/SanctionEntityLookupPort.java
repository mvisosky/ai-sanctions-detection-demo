package com.sanctions.domain.spi;

import com.sanctions.domain.screening.SanctionedEntityDocument;
import java.util.Optional;

public interface SanctionEntityLookupPort {
    Optional<SanctionedEntityDocument> findByEntityId(String entityId);
}
