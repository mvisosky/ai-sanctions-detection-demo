package com.sanctions.triage.graph;

import com.sanctions.domain.triage.TriageState;
import java.io.Serializable;

/**
 * Outcome recorded by the {@code EXECUTE_ACTION} node after executing the policy-approved side effect.
 */
public record TriageExecutionOutcome(
        TriageState targetState,
        boolean holdReleased,
        boolean rfiDispatched,
        boolean escalatedToL2,
        String detail
) implements Serializable {}
