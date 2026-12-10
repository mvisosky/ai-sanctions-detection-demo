package com.sanctions.domain.identity;

import com.sanctions.domain.billing.PricingTier;
import java.time.Instant;
import java.util.UUID;

public record MerchantTenant(
        UUID merchantId,
        String name,
        String slug,
        OnboardingSource onboardingSource,
        TenantStatus status,
        PricingTier pricingTier,
        int trialScreeningLimit,
        Instant trialEndsAt,
        boolean ssoEnforced,
        Instant createdAt
) {}
