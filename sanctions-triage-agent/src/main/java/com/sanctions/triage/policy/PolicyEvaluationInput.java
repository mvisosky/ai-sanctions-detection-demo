package com.sanctions.triage.policy;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.triage.CitationVerificationResult;
import com.sanctions.domain.triage.DispositionMemo;

/**
 * Immutable input bundle for deterministic {@link PolicyGate} evaluation.
 */
public record PolicyEvaluationInput(
        ScreeningRequest screeningRequest,
        ScreeningResult screeningResult,
        MerchantPolicyConfig frozenPolicyConfig,
        DispositionMemo dispositionMemo,
        CitationVerificationResult citationVerification,
        int priorRfiAttempts
) {}
