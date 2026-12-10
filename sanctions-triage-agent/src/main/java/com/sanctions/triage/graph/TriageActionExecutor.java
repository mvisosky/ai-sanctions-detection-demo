package com.sanctions.triage.graph;

import com.sanctions.domain.triage.PolicyDecision;
import com.sanctions.domain.triage.TriageState;

/**
 * Executes deterministic workflow side effects in the {@code EXECUTE_ACTION} graph node
 * (e.g. releasing a fulfillment hold on {@code AUTO_CLEARED}/{@code WHITELIST_CLEARED} or dispatching RFI).
 */
public interface TriageActionExecutor {
    TriageExecutionOutcome execute(
            TriageAlertContext alertContext,
            TriageState targetState,
            PolicyDecision policyDecision,
            DeterministicPrecheckResult precheckResult
    );
}
