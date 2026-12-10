package com.sanctions.triage.enrichment;

import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Read-only tool evaluating transshipment diversion and sanctioned territory risk for L1 evidence synthesis.
 */
@Component
public class TransshipmentRiskTool {

    private static final Set<String> TIER1_TRANSSHIPMENT_HUBS = Set.of("AE", "TR", "KZ", "HK", "AM", "KG");
    private static final Set<String> SANCTIONED_NEXUS_COUNTRIES = Set.of("RU", "IR", "BY", "KP", "SY");

    public TransshipmentRiskAssessment assess(ScreeningRequest request, ScreeningResult result) {
        String shippingCountry = normalizeIso(request != null ? request.shippingCountry() : null);
        String billingCountry = normalizeIso(request != null ? request.billingCountry() : null);
        boolean hubMatch = TIER1_TRANSSHIPMENT_HUBS.contains(shippingCountry)
                || TIER1_TRANSSHIPMENT_HUBS.contains(billingCountry);

        List<String> candidateCountries = List.of();
        if (result != null && result.topCandidate() != null && result.topCandidate().entity() != null) {
            candidateCountries = result.topCandidate().entity().countries().stream()
                    .map(TransshipmentRiskTool::normalizeIso)
                    .filter(c -> !c.isEmpty())
                    .toList();
        }

        List<String> nexusCountries = candidateCountries.stream()
                .filter(SANCTIONED_NEXUS_COUNTRIES::contains)
                .distinct()
                .toList();

        boolean territoryHit = result != null && result.sanctionedTerritoryHit();
        String territoryReason = result != null ? result.sanctionedTerritoryReason() : null;

        TransshipmentRiskLevel riskLevel;
        if (result != null && result.transshipmentRiskLevel() != null) {
            riskLevel = result.transshipmentRiskLevel();
        } else if (territoryHit || (hubMatch && !nexusCountries.isEmpty())) {
            riskLevel = TransshipmentRiskLevel.HIGH;
        } else if (hubMatch) {
            riskLevel = TransshipmentRiskLevel.MEDIUM;
        } else {
            riskLevel = TransshipmentRiskLevel.LOW;
        }

        String summary = buildSummary(riskLevel, territoryHit, territoryReason, shippingCountry, hubMatch, nexusCountries);

        return new TransshipmentRiskAssessment(
                riskLevel,
                territoryHit,
                territoryReason,
                shippingCountry,
                billingCountry,
                hubMatch,
                candidateCountries,
                nexusCountries,
                summary
        );
    }

    private static String buildSummary(
            TransshipmentRiskLevel riskLevel,
            boolean territoryHit,
            String territoryReason,
            String shippingCountry,
            boolean hubMatch,
            List<String> nexusCountries
    ) {
        if (territoryHit) {
            return "Sanctioned territory hit detected: " + (territoryReason != null ? territoryReason : shippingCountry);
        }
        if (hubMatch && !nexusCountries.isEmpty()) {
            return "Tier-1 transshipment hub (" + shippingCountry + ") with sanctioned entity nexus " + nexusCountries;
        }
        if (hubMatch) {
            return "Tier-1 transshipment hub (" + shippingCountry + ") without direct sanctioned nexus";
        }
        return "Transshipment risk assessed as " + riskLevel + " for shipping country " + shippingCountry;
    }

    private static String normalizeIso(String country) {
        return country == null ? "" : country.trim().toUpperCase(Locale.ROOT);
    }

    public record TransshipmentRiskAssessment(
            TransshipmentRiskLevel riskLevel,
            boolean sanctionedTerritoryHit,
            String sanctionedTerritoryReason,
            String shippingCountry,
            String billingCountry,
            boolean tier1TransshipmentHub,
            List<String> candidateCountries,
            List<String> nexusCountries,
            String summary
    ) {
        public TransshipmentRiskAssessment {
            candidateCountries = candidateCountries == null ? List.of() : List.copyOf(candidateCountries);
            nexusCountries = nexusCountries == null ? List.of() : List.copyOf(nexusCountries);
        }
    }
}
