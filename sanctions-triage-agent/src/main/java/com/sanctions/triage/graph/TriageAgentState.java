package com.sanctions.triage.graph;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.triage.CitationVerificationResult;
import com.sanctions.domain.triage.DispositionMemo;
import com.sanctions.domain.triage.PolicyDecision;
import com.sanctions.domain.triage.ToolExecutionRecord;
import com.sanctions.domain.triage.TriageRunRecord;
import com.sanctions.domain.triage.TriageState;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.AgentStateFactory;
import org.bsc.langgraph4j.state.Channel;

/**
 * Strongly typed LangGraph4j {@link AgentState} wrapper holding all immutable snapshots, tool ledger
 * records, synthesis outputs, verification outcomes, policy decisions, and audit records for a single
 * L1 sanctions triage execution.
 */
public class TriageAgentState extends AgentState {

    public static final String KEY_ALERT_CONTEXT = "alertContext";
    public static final String KEY_POLICY_CONFIG_SNAPSHOT = "policyConfigSnapshot";
    public static final String KEY_CURRENT_STATE = "currentState";
    public static final String KEY_PRECHECK_RESULT = "precheckResult";
    public static final String KEY_TOOL_LEDGER = "toolLedger";
    public static final String KEY_MODEL_PROVIDER = "modelProvider";
    public static final String KEY_MODEL_VERSION = "modelVersion";
    public static final String KEY_SYSTEM_PROMPT_SHA256 = "systemPromptSha256";
    public static final String KEY_SANITIZED_BUYER_XML = "sanitizedBuyerXml";
    public static final String KEY_RAW_DISPOSITION_MEMO = "rawDispositionMemo";
    public static final String KEY_SYNTHESIS_ERROR = "synthesisError";
    public static final String KEY_CITATION_VERIFICATION = "citationVerification";
    public static final String KEY_POLICY_DECISION = "policyDecision";
    public static final String KEY_EXECUTION_OUTCOME = "executionOutcome";
    public static final String KEY_AUDIT_RECORD = "auditRecord";

    public static final Map<String, Channel<?>> SCHEMA = Map.of();
    public static final AgentStateFactory<TriageAgentState> FACTORY = TriageAgentState::new;

    public TriageAgentState(Map<String, Object> initData) {
        super(initData);
    }

    public Optional<TriageAlertContext> alertContext() {
        return this.value(KEY_ALERT_CONTEXT);
    }

    public Optional<MerchantPolicyConfig> policyConfigSnapshot() {
        return this.value(KEY_POLICY_CONFIG_SNAPSHOT);
    }

    public TriageState currentState() {
        return this.<TriageState>value(KEY_CURRENT_STATE).orElse(TriageState.ALERT_INGESTED);
    }

    public Optional<DeterministicPrecheckResult> precheckResult() {
        return this.value(KEY_PRECHECK_RESULT);
    }

    public List<ToolExecutionRecord> toolLedger() {
        return this.<List<ToolExecutionRecord>>value(KEY_TOOL_LEDGER).orElse(List.of());
    }

    public String modelProvider() {
        return this.<String>value(KEY_MODEL_PROVIDER).orElse("");
    }

    public String modelVersion() {
        return this.<String>value(KEY_MODEL_VERSION).orElse("");
    }

    public String systemPromptSha256() {
        return this.<String>value(KEY_SYSTEM_PROMPT_SHA256).orElse("");
    }

    public Optional<String> sanitizedBuyerXml() {
        return this.value(KEY_SANITIZED_BUYER_XML);
    }

    public Optional<DispositionMemo> rawDispositionMemo() {
        return this.value(KEY_RAW_DISPOSITION_MEMO);
    }

    public Optional<String> synthesisError() {
        return this.value(KEY_SYNTHESIS_ERROR);
    }

    public Optional<CitationVerificationResult> citationVerification() {
        return this.value(KEY_CITATION_VERIFICATION);
    }

    public Optional<PolicyDecision> policyDecision() {
        return this.value(KEY_POLICY_DECISION);
    }

    public Optional<TriageExecutionOutcome> executionOutcome() {
        return this.value(KEY_EXECUTION_OUTCOME);
    }

    public Optional<TriageRunRecord> auditRecord() {
        return this.value(KEY_AUDIT_RECORD);
    }
}
