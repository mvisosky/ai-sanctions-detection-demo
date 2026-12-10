package com.sanctions.domain.compliance;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.UUID;

public record MerchantPolicyConfig(
        UUID merchantId,
        double matchThreshold,
        boolean autoClearEnabled,
        boolean shadowModeEnabled,
        boolean rfiEnabled,
        int maxRfiAttempts,
        BigDecimal mandatoryEscalationOrderValueUsd,
        BigDecimal autoClearMaxOrderValueUsd,
        boolean pepScreeningEnabled
) implements Serializable {
    public static MerchantPolicyConfig safeDefaults(UUID merchantId) {
        return new MerchantPolicyConfig(
                merchantId,
                0.88,
                false, // Suggest-Only default
                true,  // Shadow mode enabled by default
                false,
                2,
                new BigDecimal("10000.00"),
                new BigDecimal("2500.00"),
                false
        );
    }
}
