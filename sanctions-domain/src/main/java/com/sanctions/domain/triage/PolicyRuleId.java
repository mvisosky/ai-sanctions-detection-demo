package com.sanctions.domain.triage;

public enum PolicyRuleId {
    RULE_00, // Unverified citations or invalid schema -> ESCALATED_L2
    RULE_01, // TIER_1_STRICT sanction -> ESCALATED_L2
    RULE_02, // HIGH transshipment risk or sanctioned territory -> ESCALATED_L2
    RULE_03, // Order value >= mandatoryEscalationOrderValueUsd -> ESCALATED_L2
    RULE_04, // AI recommended ESCALATE_L2 -> ESCALATED_L2
    RULE_05, // Missing identifiers & RFI enabled & attempts < max -> AWAITING_RFI
    RULE_06, // Missing identifiers & RFI disabled or attempts >= max -> ESCALATED_L2
    RULE_08, // Verified hardExclusion + autoClearEnabled + >=0.95 + LOW risk + <= max value -> AUTO_CLEARED
    RULE_09, // Verified clear but guardrails / suggest-only not satisfied -> HUMAN_REVIEW_FAST_TRACK
    RULE_99  // Fail-closed fallback -> ESCALATED_L2
}
