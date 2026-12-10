package com.sanctions.triage.graph;

import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.compliance.WhitelistEntry;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.spi.WhitelistPort;
import com.sanctions.domain.triage.CitationVerificationResult;
import com.sanctions.domain.triage.DispositionMemo;
import com.sanctions.domain.triage.PolicyDecision;
import com.sanctions.domain.triage.PolicyRuleId;
import com.sanctions.domain.triage.ToolExecutionRecord;
import com.sanctions.domain.triage.TriageRunRecord;
import com.sanctions.domain.triage.TriageState;
import com.sanctions.triage.enrichment.BoundedParallelEnrichmentExecutor;
import com.sanctions.triage.policy.PolicyEvaluationInput;
import com.sanctions.triage.policy.PolicyGate;
import com.sanctions.triage.synthesis.EvidenceSynthesizer;
import com.sanctions.triage.synthesis.PromptRegistry;
import com.sanctions.triage.synthesis.TriageModelMetadata;
import com.sanctions.triage.synthesis.TriageSynthesisInput;
import com.sanctions.triage.synthesis.UntrustedDataXmlSanitizer;
import com.sanctions.triage.verification.CitationVerifier;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.StateGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Fail-closed LangGraph4j {@link StateGraph} orchestrating the L1 sanctions triage workflow:
 *
 * <pre>
 * ALERT_INGESTED
 *   -> DETERMINISTIC_PRECHECK
 *        |-- [whitelisted] --> EXECUTE_ACTION -> PERSIST_AUDIT_LOG -> END
 *        |-- [enrich] -------> PARALLEL_ENRICHMENT
 *                                -> EVIDENCE_SYNTHESIS
 *                                -> CITATION_VERIFIER
 *                                -> POLICY_GATE
 *                                -> EXECUTE_ACTION
 *                                -> PERSIST_AUDIT_LOG
 *                                -> END
 * </pre>
 */
@Component
public class SanctionsTriageGraph {

    public static final String NODE_ALERT_INGESTED = "ALERT_INGESTED";
    public static final String NODE_DETERMINISTIC_PRECHECK = "DETERMINISTIC_PRECHECK";
    public static final String NODE_PARALLEL_ENRICHMENT = "PARALLEL_ENRICHMENT";
    public static final String NODE_EVIDENCE_SYNTHESIS = "EVIDENCE_SYNTHESIS";
    public static final String NODE_CITATION_VERIFIER = "CITATION_VERIFIER";
    public static final String NODE_POLICY_GATE = "POLICY_GATE";
    public static final String NODE_EXECUTE_ACTION = "EXECUTE_ACTION";
    public static final String NODE_PERSIST_AUDIT_LOG = "PERSIST_AUDIT_LOG";

    private static final String ROUTE_WHITELISTED = "whitelisted";
    private static final String ROUTE_ENRICH = "enrich";

    private static final Logger log = LoggerFactory.getLogger(SanctionsTriageGraph.class);

    private final WhitelistPort whitelistPort;
    private final BoundedParallelEnrichmentExecutor enrichmentExecutor;
    private final PromptRegistry promptRegistry;
    private final UntrustedDataXmlSanitizer xmlSanitizer;
    private final EvidenceSynthesizer evidenceSynthesizer;
    private final TriageModelMetadata modelMetadata;
    private final CitationVerifier citationVerifier;
    private final PolicyGate policyGate;
    private final TriageActionExecutor actionExecutor;
    private final TriageAuditPersister auditPersister;
    private final CompiledGraph<TriageAgentState> compiledGraph;

    @Autowired
    public SanctionsTriageGraph(
            ObjectProvider<WhitelistPort> whitelistPortProvider,
            BoundedParallelEnrichmentExecutor enrichmentExecutor,
            PromptRegistry promptRegistry,
            UntrustedDataXmlSanitizer xmlSanitizer,
            EvidenceSynthesizer evidenceSynthesizer,
            TriageModelMetadata modelMetadata,
            CitationVerifier citationVerifier,
            PolicyGate policyGate,
            TriageActionExecutor actionExecutor,
            ObjectProvider<TriageAuditPersister> auditPersisterProvider
    ) {
        this(
                whitelistPortProvider.getIfAvailable(),
                enrichmentExecutor,
                promptRegistry,
                xmlSanitizer,
                evidenceSynthesizer,
                modelMetadata,
                citationVerifier,
                policyGate,
                actionExecutor,
                auditPersisterProvider.getIfAvailable(() -> record ->
                        log.info("TriageRunRecord persisted (no-op default): runId={}, targetState={}, rules={}",
                                record.triageRunId(), record.targetState(), record.triggeredRuleIds()))
        );
    }

    public SanctionsTriageGraph(
            WhitelistPort whitelistPort,
            BoundedParallelEnrichmentExecutor enrichmentExecutor,
            PromptRegistry promptRegistry,
            UntrustedDataXmlSanitizer xmlSanitizer,
            EvidenceSynthesizer evidenceSynthesizer,
            TriageModelMetadata modelMetadata,
            CitationVerifier citationVerifier,
            PolicyGate policyGate,
            TriageActionExecutor actionExecutor,
            TriageAuditPersister auditPersister
    ) {
        this.whitelistPort = whitelistPort;
        this.enrichmentExecutor = enrichmentExecutor;
        this.promptRegistry = promptRegistry;
        this.xmlSanitizer = xmlSanitizer;
        this.evidenceSynthesizer = evidenceSynthesizer;
        this.modelMetadata = modelMetadata != null
                ? modelMetadata
                : new TriageModelMetadata(
                        TriageModelMetadata.GOOGLE_AI_GEMINI_PROVIDER,
                        TriageModelMetadata.DEFAULT_GEMINI_MODEL,
                        false
                );
        this.citationVerifier = citationVerifier;
        this.policyGate = policyGate;
        this.actionExecutor = actionExecutor != null ? actionExecutor : new DefaultTriageActionExecutor(List.of());
        this.auditPersister = auditPersister != null ? auditPersister : record -> {};
        this.compiledGraph = buildAndCompileGraph();
    }

    /**
     * Runs the compiled fail-closed LangGraph4j state machine and returns the persisted {@link TriageRunRecord}.
     */
    public TriageRunRecord run(TriageAlertContext alertContext, MerchantPolicyConfig policyConfig) {
        TriageAgentState finalState = runAndReturnState(alertContext, policyConfig);
        return finalState.auditRecord()
                .orElseThrow(() -> new IllegalStateException("SanctionsTriageGraph terminated without producing a TriageRunRecord"));
    }

    /**
     * Runs the compiled graph and returns the complete final {@link TriageAgentState} for detailed inspection.
     */
    public TriageAgentState runAndReturnState(TriageAlertContext alertContext, MerchantPolicyConfig policyConfig) {
        if (alertContext == null) {
            throw new IllegalArgumentException("alertContext must not be null");
        }
        Map<String, Object> initialState = new LinkedHashMap<>();
        initialState.put(TriageAgentState.KEY_ALERT_CONTEXT, alertContext);
        if (policyConfig != null) {
            initialState.put(TriageAgentState.KEY_POLICY_CONFIG_SNAPSHOT, policyConfig);
        }
        initialState.put(TriageAgentState.KEY_CURRENT_STATE, TriageState.ALERT_INGESTED);

        return compiledGraph.invoke(initialState)
                .orElseThrow(() -> new IllegalStateException("SanctionsTriageGraph returned empty final state"));
    }

    private CompiledGraph<TriageAgentState> buildAndCompileGraph() {
        try {
            StateGraph<TriageAgentState> graph = new StateGraph<>(TriageAgentState.SCHEMA, TriageAgentState.FACTORY)
                    .addNode(NODE_ALERT_INGESTED, node_async(this::onAlertIngested))
                    .addNode(NODE_DETERMINISTIC_PRECHECK, node_async(this::onDeterministicPrecheck))
                    .addNode(NODE_PARALLEL_ENRICHMENT, node_async(this::onParallelEnrichment))
                    .addNode(NODE_EVIDENCE_SYNTHESIS, node_async(this::onEvidenceSynthesis))
                    .addNode(NODE_CITATION_VERIFIER, node_async(this::onCitationVerifier))
                    .addNode(NODE_POLICY_GATE, node_async(this::onPolicyGate))
                    .addNode(NODE_EXECUTE_ACTION, node_async(this::onExecuteAction))
                    .addNode(NODE_PERSIST_AUDIT_LOG, node_async(this::onPersistAuditLog))
                    .addEdge(START, NODE_ALERT_INGESTED)
                    .addEdge(NODE_ALERT_INGESTED, NODE_DETERMINISTIC_PRECHECK)
                    .addConditionalEdges(
                            NODE_DETERMINISTIC_PRECHECK,
                            edge_async(this::routeAfterPrecheck),
                            Map.of(
                                    ROUTE_WHITELISTED, NODE_EXECUTE_ACTION,
                                    ROUTE_ENRICH, NODE_PARALLEL_ENRICHMENT
                            )
                    )
                    .addEdge(NODE_PARALLEL_ENRICHMENT, NODE_EVIDENCE_SYNTHESIS)
                    .addEdge(NODE_EVIDENCE_SYNTHESIS, NODE_CITATION_VERIFIER)
                    .addEdge(NODE_CITATION_VERIFIER, NODE_POLICY_GATE)
                    .addEdge(NODE_POLICY_GATE, NODE_EXECUTE_ACTION)
                    .addEdge(NODE_EXECUTE_ACTION, NODE_PERSIST_AUDIT_LOG)
                    .addEdge(NODE_PERSIST_AUDIT_LOG, END);

            return graph.compile();
        } catch (GraphStateException e) {
            throw new IllegalStateException("Failed to compile SanctionsTriageGraph", e);
        }
    }

    private Map<String, Object> onAlertIngested(TriageAgentState state) {
        TriageAlertContext alertContext = state.alertContext()
                .orElseThrow(() -> new IllegalStateException("Missing alertContext in ALERT_INGESTED"));
        UUID merchantId = alertContext.screeningRequest() != null
                ? alertContext.screeningRequest().merchantId()
                : null;
        MerchantPolicyConfig frozenPolicy = policyGate.freezePolicySnapshot(
                state.policyConfigSnapshot().orElse(null),
                merchantId
        );

        Map<String, Object> update = new LinkedHashMap<>();
        update.put(TriageAgentState.KEY_POLICY_CONFIG_SNAPSHOT, frozenPolicy);
        update.put(TriageAgentState.KEY_MODEL_PROVIDER, modelMetadata.modelProvider());
        update.put(TriageAgentState.KEY_MODEL_VERSION, modelMetadata.modelVersion());
        update.put(TriageAgentState.KEY_SYSTEM_PROMPT_SHA256, promptRegistry.systemPromptSha256());
        update.put(TriageAgentState.KEY_CURRENT_STATE, TriageState.ALERT_INGESTED);
        return update;
    }

    private Map<String, Object> onDeterministicPrecheck(TriageAgentState state) {
        TriageAlertContext alertContext = state.alertContext().orElseThrow();
        ScreeningRequest request = alertContext.screeningRequest();
        ScreeningResult result = alertContext.screeningResult();

        boolean hardIdMatch = result != null
                && result.topCandidate() != null
                && result.topCandidate().hardIdMatch();

        Map<String, Object> update = new LinkedHashMap<>();
        update.put(TriageAgentState.KEY_CURRENT_STATE, TriageState.DETERMINISTIC_PRECHECK);

        // Comprehensively sanctioned territories NEVER qualify for whitelist short-circuit.
        boolean territoryHit = result != null && result.sanctionedTerritoryHit();
        if (!territoryHit
                && whitelistPort != null
                && request != null
                && request.merchantId() != null
                && alertContext.partyFingerprintHash() != null
                && !alertContext.partyFingerprintHash().isBlank()
                && result != null
                && result.topCandidate() != null
                && result.topCandidate().entity() != null
                && result.topCandidate().entity().canonicalId() != null) {

            Optional<WhitelistEntry> entryOpt = whitelistPort.findValidEntry(
                    request.merchantId(),
                    alertContext.partyFingerprintHash(),
                    result.topCandidate().entity().canonicalId()
            );

            if (entryOpt.isPresent() && entryOpt.get().isValid()) {
                WhitelistEntry entry = entryOpt.get();
                DeterministicPrecheckResult precheck = DeterministicPrecheckResult.whitelisted(entry);
                PolicyDecision whitelistDecision = new PolicyDecision(
                        TriageState.WHITELIST_CLEARED,
                        List.of(),
                        "Short-circuited via valid merchant whitelist entry " + entry.whitelistId()
                                + " (datasetVersionId=" + entry.datasetVersionId() + ")."
                );
                update.put(TriageAgentState.KEY_PRECHECK_RESULT, precheck);
                update.put(TriageAgentState.KEY_CITATION_VERIFICATION, CitationVerificationResult.passed());
                update.put(TriageAgentState.KEY_POLICY_DECISION, whitelistDecision);
                update.put(TriageAgentState.KEY_CURRENT_STATE, TriageState.WHITELIST_CLEARED);
                return update;
            }
        }

        DeterministicPrecheckResult precheck = DeterministicPrecheckResult.proceedToEnrichment(
                hardIdMatch,
                territoryHit
                        ? "Sanctioned territory hit; proceeding to enrichment and strict L2 policy escalation."
                        : "No active whitelist entry; proceeding to bounded parallel enrichment."
        );
        update.put(TriageAgentState.KEY_PRECHECK_RESULT, precheck);
        return update;
    }

    private String routeAfterPrecheck(TriageAgentState state) {
        return state.precheckResult()
                .filter(DeterministicPrecheckResult::whitelisted)
                .map(ignored -> ROUTE_WHITELISTED)
                .orElse(ROUTE_ENRICH);
    }

    private Map<String, Object> onParallelEnrichment(TriageAgentState state) {
        TriageAlertContext alertContext = state.alertContext().orElseThrow();
        List<ToolExecutionRecord> toolLedger = enrichmentExecutor.executeAll(
                alertContext.screeningRequest(),
                alertContext.screeningResult()
        );
        Map<String, Object> update = new LinkedHashMap<>();
        update.put(TriageAgentState.KEY_TOOL_LEDGER, List.copyOf(toolLedger));
        update.put(TriageAgentState.KEY_CURRENT_STATE, TriageState.PARALLEL_ENRICHMENT);
        return update;
    }

    private Map<String, Object> onEvidenceSynthesis(TriageAgentState state) {
        TriageAlertContext alertContext = state.alertContext().orElseThrow();
        String sanitizedBuyerXml = xmlSanitizer.wrapBuyerData(alertContext.screeningRequest());
        List<ToolExecutionRecord> toolLedger = state.toolLedger();

        Map<String, Object> update = new LinkedHashMap<>();
        update.put(TriageAgentState.KEY_SANITIZED_BUYER_XML, sanitizedBuyerXml);
        update.put(TriageAgentState.KEY_CURRENT_STATE, TriageState.EVIDENCE_SYNTHESIS);

        try {
            DispositionMemo memo = evidenceSynthesizer.synthesize(new TriageSynthesisInput(
                    alertContext.screeningRequest(),
                    alertContext.screeningResult(),
                    sanitizedBuyerXml,
                    toolLedger
            ));
            if (memo != null) {
                update.put(TriageAgentState.KEY_RAW_DISPOSITION_MEMO, memo);
            } else {
                update.put(TriageAgentState.KEY_SYNTHESIS_ERROR, "EvidenceSynthesizer returned null DispositionMemo");
            }
        } catch (Exception ex) {
            log.warn("Evidence synthesis failed; failing closed for RULE_00 escalation: {}", ex.getMessage());
            update.put(
                    TriageAgentState.KEY_SYNTHESIS_ERROR,
                    "Evidence synthesis threw " + ex.getClass().getSimpleName() + ": " + ex.getMessage()
            );
        }
        return update;
    }

    private Map<String, Object> onCitationVerifier(TriageAgentState state) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put(TriageAgentState.KEY_CURRENT_STATE, TriageState.CITATION_VERIFIER);

        Optional<String> synthesisError = state.synthesisError();
        if (synthesisError.isPresent()) {
            update.put(
                    TriageAgentState.KEY_CITATION_VERIFICATION,
                    CitationVerificationResult.failed(List.of(synthesisError.get()))
            );
            return update;
        }

        DispositionMemo memo = state.rawDispositionMemo().orElse(null);
        CitationVerificationResult result = citationVerifier.verify(memo, state.toolLedger());
        update.put(TriageAgentState.KEY_CITATION_VERIFICATION, result);
        return update;
    }

    private Map<String, Object> onPolicyGate(TriageAgentState state) {
        TriageAlertContext alertContext = state.alertContext().orElseThrow();
        MerchantPolicyConfig frozenPolicy = state.policyConfigSnapshot().orElse(null);
        DispositionMemo memo = state.rawDispositionMemo().orElse(null);
        CitationVerificationResult verification = state.citationVerification()
                .orElseGet(() -> CitationVerificationResult.failed(List.of("Missing citation verification result")));

        PolicyDecision decision = policyGate.evaluate(new PolicyEvaluationInput(
                alertContext.screeningRequest(),
                alertContext.screeningResult(),
                frozenPolicy,
                memo,
                verification,
                alertContext.priorRfiAttempts()
        ));

        Map<String, Object> update = new LinkedHashMap<>();
        update.put(TriageAgentState.KEY_POLICY_DECISION, decision);
        update.put(TriageAgentState.KEY_CURRENT_STATE, TriageState.POLICY_GATE);
        return update;
    }

    private Map<String, Object> onExecuteAction(TriageAgentState state) {
        TriageAlertContext alertContext = state.alertContext().orElseThrow();
        PolicyDecision decision = state.policyDecision()
                .orElseGet(() -> new PolicyDecision(
                        TriageState.ESCALATED_L2,
                        List.of(PolicyRuleId.RULE_99),
                        "Missing PolicyDecision in EXECUTE_ACTION; failing closed to ESCALATED_L2."
                ));
        DeterministicPrecheckResult precheck = state.precheckResult().orElse(null);

        TriageExecutionOutcome outcome = actionExecutor.execute(
                alertContext,
                decision.targetState(),
                decision,
                precheck
        );

        Map<String, Object> update = new LinkedHashMap<>();
        update.put(TriageAgentState.KEY_EXECUTION_OUTCOME, outcome);
        update.put(TriageAgentState.KEY_CURRENT_STATE, outcome.targetState());
        return update;
    }

    private Map<String, Object> onPersistAuditLog(TriageAgentState state) {
        TriageAlertContext alertContext = state.alertContext().orElseThrow();
        ScreeningRequest request = alertContext.screeningRequest();
        ScreeningResult result = alertContext.screeningResult();
        PolicyDecision decision = state.policyDecision()
                .orElseGet(() -> new PolicyDecision(
                        TriageState.ESCALATED_L2,
                        List.of(PolicyRuleId.RULE_99),
                        "Missing PolicyDecision; failing closed."
                ));
        CitationVerificationResult verification = state.citationVerification()
                .orElseGet(() -> CitationVerificationResult.failed(List.of("Missing verification result")));

        TriageRunRecord auditRecord = new TriageRunRecord(
                alertContext.triageRunId(),
                result != null ? result.screeningEventId() : null,
                result != null && result.screenedAt() != null ? result.screenedAt() : alertContext.startedAt(),
                request != null ? request.merchantId() : null,
                state.modelProvider(),
                state.modelVersion(),
                state.systemPromptSha256(),
                state.toolLedger(),
                state.rawDispositionMemo().orElse(null),
                verification.valid(),
                verification.errors(),
                state.policyConfigSnapshot().orElse(null),
                decision,
                decision.targetState(),
                decision.triggeredRuleIds(),
                Instant.now()
        );

        auditPersister.persist(auditRecord);

        Map<String, Object> update = new LinkedHashMap<>();
        update.put(TriageAgentState.KEY_AUDIT_RECORD, auditRecord);
        update.put(TriageAgentState.KEY_CURRENT_STATE, decision.targetState());
        return update;
    }
}
