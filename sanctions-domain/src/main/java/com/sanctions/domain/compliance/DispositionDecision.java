package com.sanctions.domain.compliance;

public enum DispositionDecision {
    RELEASE_FALSE_POSITIVE,
    RELEASE_WHITELIST,
    CONFIRM_BLOCK,
    ESCALATE_L2,
    REQUEST_RFI,
    AUTO_CLEAR
}
