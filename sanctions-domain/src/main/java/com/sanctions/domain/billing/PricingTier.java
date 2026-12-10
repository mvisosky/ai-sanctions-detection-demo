package com.sanctions.domain.billing;

import java.math.BigDecimal;

public enum PricingTier {
    SHOPIFY_STARTER(new BigDecimal("29.00"), 100, new BigDecimal("0.20"), 7, false),
    SHOPIFY_GROWTH(new BigDecimal("79.00"), 500, new BigDecimal("0.15"), 7, false),
    SHOPIFY_SCALE(new BigDecimal("199.00"), 2000, new BigDecimal("0.10"), 7, false),
    B2B_PRO(new BigDecimal("299.00"), 5000, new BigDecimal("0.08"), 14, true),
    B2B_ENTERPRISE(new BigDecimal("999.00"), 25000, new BigDecimal("0.05"), 14, true);

    private final BigDecimal monthlyBaseUsd;
    private final int includedScreenings;
    private final BigDecimal overagePerScreeningUsd;
    private final int trialDays;
    private final boolean b2bFeaturesEnabled;

    PricingTier(BigDecimal monthlyBaseUsd, int includedScreenings, BigDecimal overagePerScreeningUsd,
                int trialDays, boolean b2bFeaturesEnabled) {
        this.monthlyBaseUsd = monthlyBaseUsd;
        this.includedScreenings = includedScreenings;
        this.overagePerScreeningUsd = overagePerScreeningUsd;
        this.trialDays = trialDays;
        this.b2bFeaturesEnabled = b2bFeaturesEnabled;
    }

    public BigDecimal monthlyBaseUsd() { return monthlyBaseUsd; }
    public int includedScreenings() { return includedScreenings; }
    public BigDecimal overagePerScreeningUsd() { return overagePerScreeningUsd; }
    public int trialDays() { return trialDays; }
    public boolean b2bFeaturesEnabled() { return b2bFeaturesEnabled; }
}
