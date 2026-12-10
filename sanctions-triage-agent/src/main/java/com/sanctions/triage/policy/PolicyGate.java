package com.sanctions.triage.policy;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.ProgramTier;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import com.sanctions.domain.triage.CitationVerificationResult;
import com.sanctions.domain.triage.CitedEvidence;
import com.sanctions.domain.triage.DispositionMemo;
import com.sanctions.domain.triage.PolicyDecision;
import com.sanctions.domain.triage.PolicyRuleId;
import com.sanctions.domain.triage.RecommendedAction;
import com.sanctions.domain.triage.TriageState;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Pure deterministic policy gate enforcing the exact fail-closed priority table:
 * {@code RULE_00 -> RULE_01 -> RULE_02 -> RULE_03 -> RULE_04 -> RULE_05 -> RULE_06 -> RULE_08 -> RULE_09 -> RULE_99}.
 *
 * <p>Default merchant mode is Suggest-Only ({@code autoClearEnabled = false}). The LLM can never
 * unilaterally release a fulfillment hold; every release requires passing all deterministic rules.
 */
@Component
public class PolicyGate {

    public static final double AUTO_CLEAR_MIN_CONFIDENCE = 0.95;

    /**
     * Freezes a non-null {@link MerchantPolicyConfig} snapshot for the run, falling back to
     * {@link MerchantPolicyConfig#safeDefaults(UUID)} (Suggest-Only, {@code autoClearEnabled = false}).
     */
    public MerchantPolicyConfig freezePolicySnapshot(MerchantPolicyConfig candidateConfig, UUID merchantId) {
        if (candidateConfig == null) {
            return MerchantPolicyConfig.safeDefaults(merchantId);
        }
        return new MerchantPolicyConfig(
                candidateConfig.merchantId() != null ? candidateConfig.merchantId() : merchantId,
                candidateConfig.matchThreshold(),
                candidateConfig.autoClearEnabled(),
                candidateConfig.shadowModeEnabled(),
                candidateConfig.rfiEnabled(),
                candidateConfig.maxRfiAttempts(),
                candidateConfig.mandatoryEscalationOrderValueUsd() != null
                        ? candidateConfig.mandatoryEscalationOrderValueUsd()
                        : new BigDecimal("10000.00"),
                candidateConfig.autoClearMaxOrderValueUsd() != null
                        ? candidateConfig.autoClearMaxOrderValueUsd()
                        : new BigDecimal("2500.00"),
                candidateConfig.pepScreeningEnabled()
        );
    }

    public PolicyDecision evaluate(PolicyEvaluationInput input) {
        if (input == null) {
            return new PolicyDecision(
                    TriageState.ESCALATED_L2,
                    List.of(PolicyRuleId.RULE_99),
                    "Null policy evaluation input; failing closed to L2 review."
            );
        }

        ScreeningRequest request = input.screeningRequest();
        ScreeningResult result = input.screeningResult();
        UUID merchantId = request != null ? request.merchantId() : null;
        MerchantPolicyConfig policy = freezePolicySnapshot(input.frozenPolicyConfig(), merchantId);
        DispositionMemo memo = input.dispositionMemo();
        CitationVerificationResult verification = input.citationVerification();

        // RULE_00: Unverified citations or invalid schema -> ESCALATED_L2
        if (verification == null || !verification.valid() || memo == null || memo.recommendedAction() == null) {
            String detail = verification != null && !verification.errors().isEmpty()
                    ? String.join("; ", verification.errors())
                    : "DispositionMemo missing or invalid";
            return new PolicyDecision(
                    TriageState.ESCALATED_L2,
                    List.of(PolicyRuleId.RULE_00),
                    "Citation verification or schema validation failed: " + detail
            );
        }

        // RULE_01: TIER_1_STRICT sanction -> ESCALATED_L2
        ProgramTier programTier = extractProgramTier(result);
        if (programTier == ProgramTier.TIER_1_STRICT) {
            return new PolicyDecision(
                    TriageState.ESCALATED_L2,
                    List.of(PolicyRuleId.RULE_01),
                    "Matched entity belongs to TIER_1_STRICT sanctions program; mandatory L2 compliance escalation."
            );
        }

        // RULE_02: HIGH transshipment risk or sanctioned territory -> ESCALATED_L2
        boolean sanctionedTerritoryHit = result != null && result.sanctionedTerritoryHit();
        TransshipmentRiskLevel riskLevel = result != null && result.transshipmentRiskLevel() != null
                ? result.transshipmentRiskLevel()
                : TransshipmentRiskLevel.HIGH; // Fail-closed if missing
        if (sanctionedTerritoryHit || riskLevel == TransshipmentRiskLevel.HIGH) {
            return new PolicyDecision(
                    TriageState.ESCALATED_L2,
                    List.of(PolicyRuleId.RULE_02),
                    sanctionedTerritoryHit
                            ? "Comprehensively sanctioned territory hit (" + result.sanctionedTerritoryReason() + "); mandatory L2 escalation."
                            : "HIGH transshipment diversion risk detected; mandatory L2 escalation."
            );
        }

        // RULE_03: Order value >= mandatoryEscalationOrderValueUsd -> ESCALATED_L2
        BigDecimal orderValueUsd = request != null && request.orderValueUsd() != null
                ? request.orderValueUsd()
                : BigDecimal.ZERO;
        if (orderValueUsd.compareTo(policy.mandatoryEscalationOrderValueUsd()) >= 0) {
            return new PolicyDecision(
                    TriageState.ESCALATED_L2,
                    List.of(PolicyRuleId.RULE_03),
                    "Order value $" + orderValueUsd.toPlainString()
                            + " meets or exceeds mandatory L2 escalation threshold $"
                            + policy.mandatoryEscalationOrderValueUsd().toPlainString() + "."
            );
        }

        // RULE_04: AI recommended ESCALATE_L2 -> ESCALATED_L2
        if (memo.recommendedAction() == RecommendedAction.ESCALATE_L2) {
            return new PolicyDecision(
                    TriageState.ESCALATED_L2,
                    List.of(PolicyRuleId.RULE_04),
                    "L1 triage synthesis recommended ESCALATE_L2: " + memo.summaryRationale()
            );
        }

        // RULE_05 & RULE_06: Missing identifiers / REQUEST_RFI handling
        if (memo.recommendedAction() == RecommendedAction.REQUEST_RFI) {
            if (policy.rfiEnabled() && input.priorRfiAttempts() < policy.maxRfiAttempts()) {
                return new PolicyDecision(
                        TriageState.AWAITING_RFI,
                        List.of(PolicyRuleId.RULE_05),
                        "Disambiguating identifiers missing (" + memo.missingIdentifiers()
                                + ") and RFI is enabled (" + input.priorRfiAttempts()
                                + "/" + policy.maxRfiAttempts() + " attempts used)."
                );
            }
            return new PolicyDecision(
                    TriageState.ESCALATED_L2,
                    List.of(PolicyRuleId.RULE_06),
                    !policy.rfiEnabled()
                            ? "RFI requested but RFI workflow is disabled for merchant; escalating to L2."
                            : "RFI attempt limit reached (" + input.priorRfiAttempts()
                            + "/" + policy.maxRfiAttempts() + "); escalating to L2."
            );
        }

        // RULE_08 & RULE_09: Verified RECOMMEND_CLEAR evaluation
        if (memo.recommendedAction() == RecommendedAction.RECOMMEND_CLEAR) {
            boolean hasVerifiedHardExclusion = memo.citedEvidence().stream()
                    .anyMatch(PolicyGate::isVerifiedHardExclusion);
            boolean autoClearPermitted = policy.autoClearEnabled() && !policy.shadowModeEnabled();
            boolean meetsConfidence = memo.confidenceScore() >= AUTO_CLEAR_MIN_CONFIDENCE;
            boolean lowTransshipmentRisk = riskLevel == TransshipmentRiskLevel.LOW;
            boolean withinAutoClearValueCap = orderValueUsd.compareTo(policy.autoClearMaxOrderValueUsd()) <= 0;

            if (hasVerifiedHardExclusion
                    && autoClearPermitted
                    && meetsConfidence
                    && lowTransshipmentRisk
                    && withinAutoClearValueCap) {
                return new PolicyDecision(
                        TriageState.AUTO_CLEARED,
                        List.of(PolicyRuleId.RULE_08),
                        "All auto-clear guardrails satisfied: verified hard exclusion, autoClearEnabled=true (non-shadow), "
                                + "confidence=" + memo.confidenceScore()
                                + " >= " + AUTO_CLEAR_MIN_CONFIDENCE
                                + ", LOW transshipment risk, order value $" + orderValueUsd.toPlainString()
                                + " <= $" + policy.autoClearMaxOrderValueUsd().toPlainString() + "."
                );
            }

            List<String> unmetGuardrails = new ArrayList<>();
            if (!policy.autoClearEnabled()) {
                unmetGuardrails.add("merchant is in Suggest-Only mode (autoClearEnabled=false)");
            }
            if (policy.shadowModeEnabled()) {
                unmetGuardrails.add("shadowModeEnabled=true suppresses autonomous hold release");
            }
            if (!hasVerifiedHardExclusion) {
                unmetGuardrails.add("no verified hardExclusion on DATE_OF_BIRTH/CORPORATE_REGISTRY/ENTITY_TYPE");
            }
            if (!meetsConfidence) {
                unmetGuardrails.add("confidence " + memo.confidenceScore() + " < " + AUTO_CLEAR_MIN_CONFIDENCE);
            }
            if (!lowTransshipmentRisk) {
                unmetGuardrails.add("transshipmentRiskLevel=" + riskLevel + " (requires LOW)");
            }
            if (!withinAutoClearValueCap) {
                unmetGuardrails.add("orderValue $" + orderValueUsd.toPlainString()
                        + " > autoClearMaxOrderValueUsd $" + policy.autoClearMaxOrderValueUsd().toPlainString());
            }

            return new PolicyDecision(
                    TriageState.HUMAN_REVIEW_FAST_TRACK,
                    List.of(PolicyRuleId.RULE_09),
                    "Verified RECOMMEND_CLEAR routed to HUMAN_REVIEW_FAST_TRACK because: "
                            + String.join("; ", unmetGuardrails) + "."
            );
        }

        // RULE_99: Fail-closed fallback
        return new PolicyDecision(
                TriageState.ESCALATED_L2,
                List.of(PolicyRuleId.RULE_99),
                "Unhandled triage disposition state; failing closed to L2 compliance review."
        );
    }

    private static boolean isVerifiedHardExclusion(CitedEvidence evidence) {
        return evidence != null
                && evidence.hardExclusion()
                && evidence.contradictsSanctionMatch()
                && evidence.attribute() != null
                && evidence.attribute().isHardExclusionAllowed();
    }

    private static ProgramTier extractProgramTier(ScreeningResult result) {
        if (result == null) {
            return null;
        }
        CandidateMatch top = result.topCandidate();
        if (top == null || top.entity() == null) {
            return null;
        }
        return top.entity().programTier();
    }
}
