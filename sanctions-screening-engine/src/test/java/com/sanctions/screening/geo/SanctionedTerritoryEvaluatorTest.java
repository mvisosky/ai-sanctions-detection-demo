package com.sanctions.screening.geo;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import com.sanctions.domain.spi.IpGeoPort.IpGeoLocation;
import com.sanctions.screening.geo.SanctionedTerritoryEvaluator.TerritoryEvaluation;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SanctionedTerritoryEvaluatorTest {

    private LocalMaxMindIpGeoAdapter ipGeoAdapter;
    private SanctionedTerritoryEvaluator evaluator;

    @BeforeEach
    void setUp() {
        ipGeoAdapter = LocalMaxMindIpGeoAdapter.offlineWithOverrides(Map.of(
                "198.51.100.10", new IpGeoLocation("198.51.100.10", "IR", "Tehran", "Tehran", "IN_MEMORY_OVERRIDE"),
                "198.51.100.20", new IpGeoLocation("198.51.100.20", "UA", "Crimea", "Simferopol", "IN_MEMORY_OVERRIDE"),
                "198.51.100.30", new IpGeoLocation("198.51.100.30", "AE", "Dubai", "Dubai", "IN_MEMORY_OVERRIDE")
        ));
        evaluator = new SanctionedTerritoryEvaluator(ipGeoAdapter);
    }

    @ParameterizedTest
    @CsvSource({
            "IR, , , ",
            "KP, , , ",
            "CU, , , ",
            "UA, Crimea, Simferopol, 95000",
            "RU, Крым, Симферополь, 295001",
            "UA, , Sevastopol, 99011",
            "UA, Donetsk Oblast, Donetsk, 83001",
            "RU, Донецк, Мариуполь, 283001",
            "UA, Luhansk, Alchevsk, 91001",
            "RU, Луганск, , 291001"
    })
    void blocksComprehensivelySanctionedCountriesAndRegions(
            String country,
            String region,
            String city,
            String postal
    ) {
        ScreeningRequest req = requestWithGeo(country, region, city, postal, "US", null);
        TerritoryEvaluation eval = evaluator.evaluate(req);

        assertThat(eval.sanctionedTerritoryHit()).isTrue();
        assertThat(eval.reason()).isNotBlank();
        assertThat(eval.transshipmentRiskLevel()).isEqualTo(TransshipmentRiskLevel.HIGH);
    }

    @Test
    void blocksWhenCheckoutIpResolvesToIranOrCrimea() {
        ScreeningRequest iranIpReq = requestWithGeo("DE", "Berlin", "Berlin", "10115", "DE", "198.51.100.10");
        TerritoryEvaluation iranEval = evaluator.evaluate(iranIpReq);
        assertThat(iranEval.sanctionedTerritoryHit()).isTrue();
        assertThat(iranEval.reason()).contains("IR");

        ScreeningRequest crimeaIpReq = requestWithGeo("UA", "Kyiv", "Kyiv", "01001", "UA", "198.51.100.20");
        TerritoryEvaluation crimeaEval = evaluator.evaluate(crimeaIpReq);
        assertThat(crimeaEval.sanctionedTerritoryHit()).isTrue();
        assertThat(crimeaEval.reason()).contains("CRIMEA");
    }

    @Test
    void allowsNonSanctionedUkrainianCitiesLikeKyivAndLviv() {
        ScreeningRequest kyivReq = requestWithGeo("UA", "Kyiv", "Kyiv", "01001", "UA", null);
        TerritoryEvaluation eval = evaluator.evaluate(kyivReq);

        assertThat(eval.sanctionedTerritoryHit()).isFalse();
        assertThat(eval.transshipmentRiskLevel()).isEqualTo(TransshipmentRiskLevel.LOW);
    }

    @ParameterizedTest
    @CsvSource({
            "AE, RU, HIGH",
            "TR, IR, HIGH",
            "KZ, BY, HIGH",
            "HK, KP, HIGH",
            "AM, SY, HIGH",
            "KG, RU, HIGH",
            "AE, US, MEDIUM",
            "TR, DE, MEDIUM",
            "US, RU, LOW",
            "DE, US, LOW"
    })
    void computesTier1TransshipmentHubRiskTiersAccurately(
            String shippingCountry,
            String candidateCountry,
            TransshipmentRiskLevel expectedLevel
    ) {
        ScreeningRequest req = requestWithGeo(shippingCountry, null, null, null, shippingCountry, null);
        TransshipmentRiskLevel risk = evaluator.evaluateTransshipmentRisk(req, null, Set.of(candidateCountry));
        assertThat(risk).isEqualTo(expectedLevel);
    }

    @Test
    void checkoutIpInTransshipmentHubElevatesRiskWithNexusCandidate() {
        ScreeningRequest req = requestWithGeo("DE", "Hamburg", "Hamburg", "20095", "DE", "198.51.100.30");
        TerritoryEvaluation stage0 = evaluator.evaluate(req);
        assertThat(stage0.sanctionedTerritoryHit()).isFalse();
        assertThat(stage0.transshipmentRiskLevel()).isEqualTo(TransshipmentRiskLevel.MEDIUM);

        TransshipmentRiskLevel withRuCandidate = evaluator.evaluateTransshipmentRisk(
                req, stage0.resolvedIpLocation(), Set.of("RU"));
        assertThat(withRuCandidate).isEqualTo(TransshipmentRiskLevel.HIGH);
    }

    private static ScreeningRequest requestWithGeo(
            String shippingCountry,
            String shippingRegion,
            String shippingCity,
            String shippingPostal,
            String billingCountry,
            String checkoutIp
    ) {
        return new ScreeningRequest(
                UUID.randomUUID(),
                ConnectorType.SHOPIFY,
                "ORD-GEO",
                "FO-GEO",
                "John Doe",
                null,
                EntitySchemaType.PERSON,
                shippingCountry,
                shippingRegion,
                shippingCity,
                shippingPostal,
                billingCountry,
                checkoutIp,
                "john@example.com",
                null,
                null,
                List.of(),
                new BigDecimal("120.00"),
                null,
                List.of()
        );
    }
}
