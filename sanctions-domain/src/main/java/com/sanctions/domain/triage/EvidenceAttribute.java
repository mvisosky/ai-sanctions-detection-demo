package com.sanctions.domain.triage;

public enum EvidenceAttribute {
    DATE_OF_BIRTH,
    CORPORATE_REGISTRY,
    ENTITY_TYPE,
    GEOGRAPHY,
    NAME_SIMILARITY,
    ORDER_HISTORY,
    EMAIL_DOMAIN,
    IDENTIFICATION,
    OTHER;

    public boolean isHardExclusionAllowed() {
        return this == DATE_OF_BIRTH || this == CORPORATE_REGISTRY || this == ENTITY_TYPE;
    }
}
