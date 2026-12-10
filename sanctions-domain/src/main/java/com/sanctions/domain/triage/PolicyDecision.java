package com.sanctions.domain.triage;

import java.util.List;

public record PolicyDecision(
        TriageState targetState,
        List<PolicyRuleId> triggeredRuleIds,
        String reasoning
) {
    public PolicyDecision {
        triggeredRuleIds = triggeredRuleIds == null ? List.of() : List.copyOf(triggeredRuleIds);
    }
}
