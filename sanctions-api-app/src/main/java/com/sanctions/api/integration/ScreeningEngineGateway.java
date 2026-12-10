package com.sanctions.api.integration;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;

/**
 * Clean facade decoupling API controllers and the async outbox worker from the
 * underlying two-stage OpenSearch + deterministic scoring engine implementation.
 */
public interface ScreeningEngineGateway {
    ScreeningResult screen(ScreeningRequest request, MerchantPolicyConfig policyConfig);
}
