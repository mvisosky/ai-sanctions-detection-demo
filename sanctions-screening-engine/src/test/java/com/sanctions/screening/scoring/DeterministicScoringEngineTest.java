package com.sanctions.screening.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ProgramTier;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScoreAdjustment;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.screening.scoring.DeterministicScoringEngine.NameMatchResult;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.junit.jupiter.api.Test;

class DeterministicScoringEngineTest {

    private final DeterministicScoringEngine engine = new DeterministicScoringEngine();

    @Test
    void exactCompositeNameSimilarityMathMatchesFormula() {
        NameMatchResult result = engine.computeNameSimilarity("Viktor Bout", "Victor Bout");

        double expectedJw = new JaroWinklerSimilarity().apply("viktor bout", "victor bout");
        double expectedTsr = engine.tokenSetRatio("viktor bout", "victor bout");
        double expectedPhon = engine.phoneticDiceOverlap("viktor bout", "victor bout");
        double expectedComposite = 0.45 * expectedJw + 0.35 * expectedTsr + 0.20 * expectedPhon;

        assertThat(result.jaroWinkler()).isCloseTo(expectedJw, within(1e-9));
        assertThat(result.tokenSetRatio()).isCloseTo(expectedTsr, within(1e-9));
        assertThat(result.phoneticDice()).isCloseTo(expectedPhon, within(1e-9));
        assertThat(result.compositeScore()).isCloseTo(expectedComposite, within(1e-9));
        assertThat(result.phoneticDice()).isEqualTo(1.0); // Viktor and Victor share DoubleMetaphone FKTR
        assertThat(result.compositeScore()).isGreaterThan(0.90);
    }

    @Test
    void hardUniqueIdOverrideAlwaysReturnsOnePointZero() {
        SanctionedEntityDocument vessel = new SanctionedEntityDocument(
                "os-vessel-1",
                "os-vessel-1",
                "hash-v1",
                EntitySchemaType.VESSEL,
                ProgramTier.TIER_1_STRICT,
                true,
                List.of("M/V Northern Star"),
                List.of(),
                List.of(),
                List.of("IR"),
                List.of(),
                List.of(),
                List.of("IMO9123456", "9123456"),
                List.of("IRAN-EO13876")
        );

        ScreeningRequest request = baseRequest(
                "Completely Different Name",
                null,
                EntitySchemaType.VESSEL,
                "US",
                null,
                null,
                List.of("IMO 9123456")
        );

        CandidateMatch match = engine.score(request, vessel);

        assertThat(match.hardIdMatch()).isTrue();
        assertThat(match.finalScore()).isCloseTo(1.00, within(1e-9));
        assertThat(match.adjustments())
                .extracting(ScoreAdjustment::code)
                .contains("HARD_UNIQUE_ID_OVERRIDE");
    }

    @Test
    void corroboratedWeakAliasTriggersFloor086WhenCountryOrBirthYearMatches() {
        SanctionedEntityDocument entity = new SanctionedEntityDocument(
                "os-person-weak",
                "os-person-weak",
                "hash-w1",
                EntitySchemaType.PERSON,
                ProgramTier.TIER_1_STRICT,
                true,
                List.of("Aleksandr Petrovich Ivanov"),
                List.of("Sasha Volkov"),
                List.of(),
                List.of("RU"),
                List.of("1972-04-11"),
                List.of(1972),
                List.of(),
                List.of("SDGT")
        );

        // Corroborated by country match (RU)
        ScreeningRequest corroboratedByCountry = baseRequest(
                "Sasha Volkov", null, EntitySchemaType.PERSON, "RU", null, null, List.of());
        CandidateMatch countryMatch = engine.score(corroboratedByCountry, entity);
        assertThat(countryMatch.nameSimilarity()).isLessThan(0.75);
        assertThat(countryMatch.corroboratedWeakAlias()).isTrue();
        assertThat(countryMatch.finalScore()).isCloseTo(0.86, within(1e-9));
        assertThat(countryMatch.matchedAlias()).isEqualTo("Sasha Volkov");

        // Corroborated by birth year match (1972) even with non-matching country
        ScreeningRequest corroboratedByDob = baseRequest(
                "Sasha Volkov", null, EntitySchemaType.PERSON, "US", null, 1972, List.of());
        CandidateMatch dobMatch = engine.score(corroboratedByDob, entity);
        assertThat(dobMatch.nameSimilarity()).isLessThan(0.75);
        assertThat(dobMatch.corroboratedWeakAlias()).isTrue();
        assertThat(dobMatch.finalScore()).isCloseTo(0.86, within(1e-9));

        // Uncorroborated weak alias (wrong country, no matching birth year) -> IGNORED
        ScreeningRequest uncorroborated = baseRequest(
                "Sasha Volkov", null, EntitySchemaType.PERSON, "US", null, 1995, List.of());
        CandidateMatch ignored = engine.score(uncorroborated, entity);
        assertThat(ignored.corroboratedWeakAlias()).isFalse();
        assertThat(ignored.finalScore()).isLessThan(0.75);
    }

    @Test
    void contextualDeltasApplyCorrectlyAndClampToUnitInterval() {
        SanctionedEntityDocument person = new SanctionedEntityDocument(
                "os-person-2",
                "os-person-2",
                "hash-p2",
                EntitySchemaType.PERSON,
                ProgramTier.TIER_2_STANDARD,
                true,
                List.of("Sergei Sokolov"),
                List.of(),
                List.of(),
                List.of("RU"),
                List.of("1980-08-15"),
                List.of(1980),
                List.of(),
                List.of("RUSSIA-EO14024")
        );

        // 1. Aligned type (+0.04) + direct geo (+0.06) + exact DOB (+0.15) -> clamped to 1.00
        ScreeningRequest exactAll = baseRequest(
                "Sergei Sokolov", null, EntitySchemaType.PERSON, "RU", "1980-08-15", 1980, List.of());
        CandidateMatch highMatch = engine.score(exactAll, person);
        assertThat(highMatch.nameSimilarity()).isCloseTo(1.00, within(1e-9));
        assertThat(highMatch.finalScore()).isCloseTo(1.00, within(1e-9));
        assertThat(highMatch.adjustments())
                .extracting(ScoreAdjustment::code)
                .containsExactly("ENTITY_TYPE_ALIGNED", "GEO_DIRECT_MATCH", "DOB_EXACT_MATCH");

        // 2. Transshipment hub (+0.05) + birth year match (+0.05) + aligned type (+0.04)
        ScreeningRequest hubAndYear = baseRequest(
                "Sergey Sokolov", null, EntitySchemaType.PERSON, "AE", null, 1980, List.of());
        CandidateMatch hubMatch = engine.score(hubAndYear, person);
        assertThat(hubMatch.adjustments())
                .extracting(ScoreAdjustment::code)
                .containsExactly("ENTITY_TYPE_ALIGNED", "GEO_TRANSSHIPMENT_HUB", "DOB_YEAR_MATCH");
        double expectedHubScore = Math.min(1.0, hubMatch.nameSimilarity() + 0.04 + 0.05 + 0.05);
        assertThat(hubMatch.finalScore()).isCloseTo(expectedHubScore, within(1e-9));

        // 3. Entity type mismatch (-0.12) + domestic non-nexus (-0.05) + DOB year mismatch (-0.25) = -0.42
        ScreeningRequest allPenalties = baseRequest(
                "Sergei Sokolov", "Sergei Sokolov LLC", EntitySchemaType.COMPANY, "US", "1999-01-01", 1999, List.of());
        CandidateMatch penalized = engine.score(allPenalties, person);
        assertThat(penalized.adjustments())
                .extracting(ScoreAdjustment::code)
                .containsExactly("ENTITY_TYPE_MISMATCH", "GEO_DOMESTIC_NON_NEXUS", "DOB_YEAR_MISMATCH");
        assertThat(penalized.finalScore()).isCloseTo(1.00 - 0.12 - 0.05 - 0.25, within(1e-9));
    }

    private static ScreeningRequest baseRequest(
            String partyName,
            String companyName,
            EntitySchemaType typeHint,
            String shippingCountry,
            String birthDate,
            Integer birthYear,
            List<String> idNumbers
    ) {
        return new ScreeningRequest(
                UUID.randomUUID(),
                ConnectorType.DIRECT_API,
                "ORD-1",
                "FO-1",
                partyName,
                companyName,
                typeHint,
                shippingCountry,
                null,
                null,
                null,
                shippingCountry,
                null,
                "buyer@example.com",
                birthDate,
                birthYear,
                idNumbers,
                new BigDecimal("500.00"),
                null,
                List.of("Industrial Valves")
        );
    }
}
