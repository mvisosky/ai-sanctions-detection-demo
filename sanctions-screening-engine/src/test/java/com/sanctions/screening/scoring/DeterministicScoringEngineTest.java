package com.sanctions.screening.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.NameMatchChannel;
import com.sanctions.domain.screening.NameMatchEvidence;
import com.sanctions.domain.screening.ProgramTier;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScoreAdjustment;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.matching.NameMatcher;
import com.sanctions.matching.score.NameMatchingSettings;
import com.sanctions.screening.recall.RecalledCandidate;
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

    @Test
    void requestedExamplesReachTheDefaultThresholdWithAuditableEvidence() {
        // Phonetic similarity: Jesus -> Heyzeus -> Haezoos
        SanctionedEntityDocument jesus = entity(EntitySchemaType.PERSON, List.of("Jesus Garcia"), List.of());
        for (String soundAlike : List.of("Heyzeus Garcia", "Haezoos Garcia")) {
            CandidateMatch match = engine.score(
                    baseRequest(soundAlike, null, EntitySchemaType.PERSON, null, null, null, List.of()), jesus);
            assertThat(match.finalScore()).as(soundAlike).isGreaterThanOrEqualTo(DEFAULT_THRESHOLD);
            assertThat(channels(match)).as(soundAlike).contains(NameMatchChannel.PHONETIC);
        }

        // Transliteration and spelling variants: Abdul Rasheed -> Abd al-Rashid
        CandidateMatch transliterated = engine.score(
                baseRequest("Abdul Rasheed", null, EntitySchemaType.PERSON, null, null, null, List.of()),
                entity(EntitySchemaType.PERSON, List.of("Abd al-Rashid"), List.of()));
        assertThat(transliterated.finalScore()).isGreaterThanOrEqualTo(DEFAULT_THRESHOLD);
        assertThat(channels(transliterated)).contains(NameMatchChannel.TRANSLITERATION);

        // Nicknames and honorifics: William - Will - Bill - Billy
        SanctionedEntityDocument william = entity(EntitySchemaType.PERSON, List.of("William Clinton"), List.of());
        for (String nickname : List.of("Will Clinton", "Bill Clinton", "Billy Clinton", "Dr. Billy Clinton")) {
            CandidateMatch match = engine.score(
                    baseRequest(nickname, null, EntitySchemaType.PERSON, null, null, null, List.of()), william);
            assertThat(match.finalScore()).as(nickname).isGreaterThanOrEqualTo(DEFAULT_THRESHOLD);
            assertThat(channels(match)).as(nickname).contains(NameMatchChannel.NICKNAME);
            assertThat(match.matchedAlias()).isEqualTo("William Clinton");
        }

        // Semantic similarity: Eagles Pharma Inc -> Eagle Drugs Co.
        CandidateMatch semantic = engine.score(
                baseRequest(null, "Eagles Pharma Inc", EntitySchemaType.COMPANY, null, null, null, List.of()),
                entity(EntitySchemaType.COMPANY, List.of("Eagle Drugs Co."), List.of()));
        assertThat(semantic.finalScore()).isGreaterThanOrEqualTo(DEFAULT_THRESHOLD);
        assertThat(channels(semantic)).contains(NameMatchChannel.SEMANTIC);
        assertThat(semantic.nameEvidence())
                .anySatisfy(e -> assertThat(e.detail()).isEqualTo("business concept PHARMA"));
    }

    @Test
    void fuzzyChannelsDoNotOutweighADifferentFamilyNameOrBusiness() {
        CandidateMatch nicknameOnly = engine.score(
                baseRequest("Bill Smith", null, EntitySchemaType.PERSON, null, null, null, List.of()),
                entity(EntitySchemaType.PERSON, List.of("William Jones"), List.of()));
        assertThat(nicknameOnly.finalScore()).isLessThan(0.75);

        CandidateMatch soundAlikeOnly = engine.score(
                baseRequest("Heyzeus Garcia", null, EntitySchemaType.PERSON, null, null, null, List.of()),
                entity(EntitySchemaType.PERSON, List.of("Jesus Hernandez"), List.of()));
        assertThat(soundAlikeOnly.finalScore()).isLessThan(0.75);

        CandidateMatch synonymOnly = engine.score(
                baseRequest(null, "Eagle Pharma", EntitySchemaType.COMPANY, null, null, null, List.of()),
                entity(EntitySchemaType.COMPANY, List.of("Falcon Drugs"), List.of()));
        assertThat(synonymOnly.finalScore()).isLessThan(0.75);
    }

    @Test
    void matchWithNoAnchoredWordIsCappedBelowTheThresholdAndNeedsCorroboration() {
        SanctionedEntityDocument jesus = new SanctionedEntityDocument(
                "os-mx-1", "os-mx-1", "hash", EntitySchemaType.PERSON, ProgramTier.TIER_2_STANDARD, true,
                List.of("Jesus"), List.of(), List.of(), List.of("MX"), List.of(), List.of(), List.of(), List.of("SDNTK"));

        // The name alone is a sound-alike with nothing anchoring it.
        CandidateMatch soundAlike = engine.score(
                baseRequest("Heyzeus", null, EntitySchemaType.PERSON, null, null, null, List.of()), jesus);
        assertThat(soundAlike.nameSimilarity()).isCloseTo(0.84, within(1e-9));
        assertThat(soundAlike.nameSimilarity()).isLessThan(DEFAULT_THRESHOLD);
        // With only entity-type alignment (+0.04) it lands exactly on the default threshold. This is
        // the boundary the soft-only cap is calibrated to; changing either number moves it.
        assertThat(soundAlike.finalScore()).isEqualTo(DEFAULT_THRESHOLD);

        // Different, non-nexus geography pushes it clearly below the threshold ...
        CandidateMatch elsewhere = engine.score(
                baseRequest("Heyzeus", null, EntitySchemaType.PERSON, "US", null, null, List.of()), jesus);
        assertThat(elsewhere.finalScore()).isLessThan(DEFAULT_THRESHOLD);

        // ... while matching geography corroborates it.
        CandidateMatch sameCountry = engine.score(
                baseRequest("Heyzeus", null, EntitySchemaType.PERSON, "MX", null, null, List.of()), jesus);
        assertThat(sameCountry.finalScore()).isGreaterThanOrEqualTo(DEFAULT_THRESHOLD);
    }

    @Test
    void newChannelsNeverApplyToWeakAliases() {
        // "William Clinton" appears only as a weak alias; the nickname channel must not reach it.
        SanctionedEntityDocument weakOnly = entity(
                EntitySchemaType.PERSON, List.of("Aleksandr Petrovich Ivanov"), List.of("William Clinton"));

        CandidateMatch match = engine.score(
                baseRequest("Billy Clinton", null, EntitySchemaType.PERSON, "RU", null, null, List.of()), weakOnly);

        assertThat(match.corroboratedWeakAlias()).isFalse();
        assertThat(match.finalScore()).isLessThan(0.75);
        assertThat(match.nameEvidence()).isEmpty();
    }

    @Test
    void derivedRomanizationVariantsAreScoredLikeStrongNames() {
        // strong_names holds ICU's generic romanization of "Юрий Чайка"; the ETL derives the list-style one.
        SanctionedEntityDocument chaika = entity(EntitySchemaType.PERSON, List.of("Urij Cajka"), List.of());
        ScreeningRequest request = baseRequest("Yuri Chaika", null, EntitySchemaType.PERSON, null, null, null, List.of());

        CandidateMatch withoutVariant = engine.score(request, chaika);
        assertThat(withoutVariant.finalScore()).isLessThan(DEFAULT_THRESHOLD);

        CandidateMatch withVariant = engine.score(
                request, new RecalledCandidate(chaika, List.of("Yuriy Chayka"), null, null, null), null);
        assertThat(withVariant.nameSimilarity()).isGreaterThanOrEqualTo(0.95);
        assertThat(withVariant.matchedAlias()).isEqualTo("Yuriy Chayka");
        assertThat(channels(withVariant)).contains(NameMatchChannel.TRANSLITERATION);
    }

    @Test
    void embeddingSimilarityIsCappedAndCannotAlertWithoutADistinctiveWordInCommon() {
        ScreeningRequest request =
                baseRequest(null, "Eagle Pharma", EntitySchemaType.COMPANY, null, null, null, List.of());

        // No word in common with the listed name: held at the soft-only cap.
        SanctionedEntityDocument translated = entity(EntitySchemaType.COMPANY, List.of("Orel Lekarstva"), List.of());
        CandidateMatch unanchored = engine.score(request, RecalledCandidate.of(translated)
                .withSemanticSignal(0.97, "Орёл Лекарства", "test-model"), null);
        assertThat(unanchored.nameSimilarity()).isCloseTo(0.84, within(1e-9));
        assertThat(unanchored.nameEvidence()).anySatisfy(e -> {
            assertThat(e.channel()).isEqualTo(NameMatchChannel.SEMANTIC);
            assertThat(e.similarity()).isEqualTo(0.97);
            assertThat(e.detail()).contains("test-model").contains("no distinctive word in common");
        });

        // The distinctive word matches: the embedding may lift the score to its anchored cap.
        SanctionedEntityDocument sameName = entity(EntitySchemaType.COMPANY, List.of("Eagle Medicaments"), List.of());
        CandidateMatch lexicalOnly = engine.score(request, sameName);
        assertThat(lexicalOnly.nameSimilarity()).isLessThan(0.75);
        CandidateMatch anchored = engine.score(request, RecalledCandidate.of(sameName)
                .withSemanticSignal(0.97, "Eagle Medicaments", "test-model"), null);
        assertThat(anchored.nameSimilarity()).isCloseTo(0.90, within(1e-9));

        // Below the cosine floor the embedding is ignored entirely.
        CandidateMatch weak = engine.score(request, RecalledCandidate.of(sameName)
                .withSemanticSignal(0.55, "Eagle Medicaments", "test-model"), null);
        assertThat(weak.nameSimilarity()).isEqualTo(lexicalOnly.nameSimilarity());
        assertThat(channels(weak)).doesNotContain(NameMatchChannel.SEMANTIC);

        // Embeddings are for organisation names; a person candidate never uses them.
        SanctionedEntityDocument person = entity(EntitySchemaType.PERSON, List.of("Igor Orlov"), List.of());
        CandidateMatch personMatch = engine.score(
                baseRequest("Eagle Pharma", null, EntitySchemaType.PERSON, null, null, null, List.of()),
                RecalledCandidate.of(person).withSemanticSignal(0.99, "Igor Orlov", "test-model"), null);
        assertThat(channels(personMatch)).doesNotContain(NameMatchChannel.SEMANTIC);
        assertThat(personMatch.nameSimilarity()).isLessThan(0.75);
    }

    @Test
    void channelsCanBeSwitchedOffThroughSettings() {
        DeterministicScoringEngine legacyOnly = new DeterministicScoringEngine(
                new NameMatcher(NameMatchingSettings.allChannelsDisabled()));
        SanctionedEntityDocument william = entity(EntitySchemaType.PERSON, List.of("William Clinton"), List.of());
        ScreeningRequest request =
                baseRequest("Billy Clinton", null, EntitySchemaType.PERSON, null, null, null, List.of());

        assertThat(engine.score(request, william).finalScore()).isGreaterThanOrEqualTo(DEFAULT_THRESHOLD);
        assertThat(legacyOnly.score(request, william).finalScore()).isLessThan(DEFAULT_THRESHOLD);
    }

    private static final double DEFAULT_THRESHOLD = 0.88;

    private static List<NameMatchChannel> channels(CandidateMatch match) {
        return match.nameEvidence().stream().map(NameMatchEvidence::channel).toList();
    }

    private static SanctionedEntityDocument entity(
            EntitySchemaType type, List<String> strongNames, List<String> weakAliases) {
        return new SanctionedEntityDocument(
                "os-test-1", "os-test-1", "hash-test", type, ProgramTier.TIER_2_STANDARD, true,
                strongNames, weakAliases, List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of("TEST-PROGRAM"));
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
