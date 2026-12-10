package com.sanctions.domain.triage;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import java.io.Serializable;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record TriageRunRecord(
        UUID triageRunId,
        UUID screeningEventId,
        Instant screeningEventCreatedAt,
        UUID merchantId,
        String modelProvider,
        String modelVersion,
        String systemPromptSha256,
        List<ToolExecutionRecord> toolLedger,
        DispositionMemo rawDispositionMemo,
        boolean citationVerificationValid,
        List<String> citationVerificationErrors,
        MerchantPolicyConfig policyConfigSnapshot,
        PolicyDecision policyDecision,
        TriageState targetState,
        List<PolicyRuleId> triggeredRuleIds,
        Instant createdAt
) implements Serializable {
    public TriageRunRecord {
        toolLedger = toolLedger == null ? List.of() : List.copyOf(toolLedger);
        citationVerificationErrors = citationVerificationErrors == null ? List.of() : List.copyOf(citationVerificationErrors);
        triggeredRuleIds = triggeredRuleIds == null ? List.of() : List.copyOf(triggeredRuleIds);
    }
}
