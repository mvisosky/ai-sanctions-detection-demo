package com.sanctions.domain.triage;

import java.io.Serializable;
import java.util.List;

public record PolicyDecision(
        TriageState targetState,
        List<PolicyRuleId> triggeredRuleIds,
        String reasoning
) implements Serializable {
    public PolicyDecision {
        triggeredRuleIds = triggeredRuleIds == null ? List.of() : List.copyOf(triggeredRuleIds);
    }
}
