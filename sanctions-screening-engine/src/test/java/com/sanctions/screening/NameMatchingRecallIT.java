package com.sanctions.screening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.NameMatchChannel;
import com.sanctions.domain.screening.NameMatchEvidence;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.spi.NameEmbeddingPort;
import com.sanctions.etl.FtMTwoPassIngestionPipeline;
import com.sanctions.etl.opensearch.DeltaWhitelistInvalidator;
import com.sanctions.etl.opensearch.OpenSearchClientFactory;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService.CanaryVerificationReport;
import com.sanctions.etl.opensearch.OpenSearchIndexSchemaFactory;
import com.sanctions.etl.transform.EntityNormalizer;
import com.sanctions.etl.transform.NameSearchFieldsBuilder;
import com.sanctions.matching.NameMatcher;
import com.sanctions.matching.NameMatchingRuleset;
import com.sanctions.matching.analysis.NameAnalyzer;
import com.sanctions.screening.geo.LocalMaxMindIpGeoAdapter;
import com.sanctions.screening.geo.SanctionedTerritoryEvaluator;
import com.sanctions.screening.recall.OpenSearchRecallClient;
import com.sanctions.screening.recall.RecalledCandidate;
import com.sanctions.screening.scoring.DeterministicScoringEngine;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * End-to-end check of name matching against a real OpenSearch 2.19 node built from
 * {@code docker/opensearch/Dockerfile}: fixtures are normalized, enriched and bulk-indexed through
 * the real ETL schema and lifecycle (canaries included), then screened through the real Stage 1
 * recall client and Stage 2 scoring engine.
 *
 * <p>Run explicitly, like the other Testcontainers ITs:
 * {@code mvn test -pl sanctions-screening-engine -am -Dtest=NameMatchingRecallIT}.
 */
@Testcontainers
class NameMatchingRecallIT {

    private static final int VECTOR_DIMENSION = 8;

    @Container
    static final GenericContainer<?> OPENSEARCH = new GenericContainer<>(
            new ImageFromDockerfile("sanctions-opensearch-it", false)
                    .withFileFromPath("Dockerfile", Path.of("..", "docker", "opensearch", "Dockerfile")))
            .withEnv("discovery.type", "single-node")
            .withEnv("DISABLE_SECURITY_PLUGIN", "true")
            .withEnv("DISABLE_INSTALL_DEMO_CONFIG", "true")
            .withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withExposedPorts(9200)
            .waitingFor(Wait.forHttp("/_cluster/health").forPort(9200).forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(4)));

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final FixedVectorEmbeddingPort EMBEDDINGS = new FixedVectorEmbeddingPort();

    private static OpenSearchClient client;
    private static OpenSearchRecallClient recallClient;
    private static TwoStageScreeningService screeningService;

    @BeforeAll
    static void indexFixturesThroughTheRealEtlPath() throws Exception {
        String uri = "http://" + OPENSEARCH.getHost() + ":" + OPENSEARCH.getMappedPort(9200);
        client = OpenSearchClientFactory.create(uri, "", "", MAPPER);

        OpenSearchIndexSchemaFactory schemaFactory = new OpenSearchIndexSchemaFactory(MAPPER, VECTOR_DIMENSION);
        OpenSearchIndexLifecycleService lifecycle = new OpenSearchIndexLifecycleService(
                client, schemaFactory, new DeltaWhitelistInvalidator());
        String index = lifecycle.createPhysicalIndex("it-" + UUID.randomUUID(), 1);

        Path fixture = Path.of(NameMatchingRecallIT.class
                .getResource("/fixtures/name-matching-entities.ftm.json").toURI());
        FtMTwoPassIngestionPipeline pipeline = new FtMTwoPassIngestionPipeline(
                MAPPER, new EntityNormalizer(), 5, new NameSearchFieldsBuilder(new NameAnalyzer(), EMBEDDINGS));
        pipeline.execute(fixture, batch -> {
            try {
                lifecycle.bulkIndexDocuments(index, batch);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, null);
        lifecycle.finalizeIndexForServing(index, 0);

        // All eight canaries, including the name-matching ones, must pass on a real index.
        CanaryVerificationReport canaries = lifecycle.runCanarySmokeQueries(
                index, OpenSearchIndexLifecycleService.defaultCanarySuite());
        assertThat(canaries.allPassed()).isTrue();
        assertThat(canaries.outcomes()).hasSize(8);
        lifecycle.atomicSwapLiveAlias(index);

        NameMatcher matcher = new NameMatcher();
        recallClient = new OpenSearchRecallClient(
                client, OpenSearchIndexLifecycleService.LIVE_ALIAS, 75, matcher, EMBEDDINGS);
        screeningService = new TwoStageScreeningService(
                new SanctionedTerritoryEvaluator(LocalMaxMindIpGeoAdapter.offlineWithOverrides(Map.of())),
                recallClient,
                new DeterministicScoringEngine(matcher),
                null);
    }

    @AfterAll
    static void closeClient() throws IOException {
        if (client != null) {
            client._transport().close();
        }
    }

    @Test
    void phoneticSimilarityIsRecalledAndHeld() {
        for (String soundAlike : List.of("Heyzeus Garcia", "Haezoos Garcia")) {
            ScreeningResult result = screen(person(soundAlike));
            assertHeldOn(result, "nm-person-jesus", NameMatchChannel.PHONETIC);
        }
    }

    @Test
    void transliterationVariantIsRecalledAndHeld() {
        ScreeningResult result = screen(person("Abdul Rasheed"));
        assertHeldOn(result, "nm-person-rashid", NameMatchChannel.TRANSLITERATION);
        // The neighbouring "Abd al-Rahman" shares only "Abd" and must not out-rank or tie it.
        assertThat(scoreOf(result, "nm-person-rahman")).isLessThan(0.75);
    }

    @Test
    void nicknameIsRecalledAndHeldButNeverThroughAWeakAlias() {
        for (String nickname : List.of("Bill Clinton", "Billy Clinton", "Will Clinton", "Dr. Billy Clinton")) {
            ScreeningResult result = screen(person(nickname));
            assertHeldOn(result, "nm-person-william", NameMatchChannel.NICKNAME);
        }

        // "Billy Clinton" is a weak alias of another entity. Weak aliases are not indexed and feed no
        // derived field, so that entity is not even recalled.
        List<String> recalledIds = recallClient.recallCandidates(person("Billy Clinton")).stream()
                .map(SanctionedEntityDocument::entityId)
                .toList();
        assertThat(recalledIds).contains("nm-person-william").doesNotContain("nm-person-weak-only");
    }

    @Test
    void semanticSimilarityOfCompanyNamesIsRecalledAndHeld() {
        ScreeningResult result = screen(company("Eagles Pharma Inc"));
        assertHeldOn(result, "nm-company-eagle", NameMatchChannel.SEMANTIC);

        // A synonymous business word without the distinctive name is not a match.
        ScreeningResult different = screen(company("Falcon Drugs"));
        assertThat(different.status()).isEqualTo(ScreeningStatus.CLEARED);

        // Delisted entities stay filtered out, however well they match.
        assertThat(different.candidates()).noneMatch(c -> c.entity().entityId().equals("nm-company-delisted"));
        assertThat(result.candidates()).noneMatch(c -> c.entity().entityId().equals("nm-company-delisted"));
    }

    @Test
    void cyrillicListEntryIsFoundFromALatinSpellingAndFromCyrillic() {
        // The list entry exists only in Cyrillic. The ETL's BGN romanization lives in name_variants.
        ScreeningResult latin = screen(person("Yuri Chaika"));
        assertHeldOn(latin, "nm-person-chaika", NameMatchChannel.TRANSLITERATION);
        assertThat(latin.topCandidate().matchedAlias()).isEqualTo("Yuriy Chayka");

        ScreeningResult cyrillic = screen(person("Юрий Чайка"));
        assertThat(cyrillic.status()).isEqualTo(ScreeningStatus.HELD_FOR_REVIEW);
        assertThat(cyrillic.topCandidate().entity().entityId()).isEqualTo("nm-person-chaika");
    }

    @Test
    void misspellingIsRecalledAndHeld() {
        ScreeningResult result = screen(person("Wiliam Clintn"));
        assertThat(result.status()).isEqualTo(ScreeningStatus.HELD_FOR_REVIEW);
        assertThat(result.topCandidate().entity().entityId()).isEqualTo("nm-person-william");
    }

    @Test
    void differentFamilyNameIsNotHeldByANicknameOrSoundAlikeAlone() {
        assertThat(screen(person("Bill Smith")).status()).isEqualTo(ScreeningStatus.CLEARED);
        assertThat(screen(person("Heyzeus Lopez")).status()).isEqualTo(ScreeningStatus.CLEARED);
    }

    @Test
    void embeddingSearchRecallsACompanyWithNoWordInCommonAndReportsItsCosine() {
        // The fixed vectors place this query at cosine 0.96 from "Eagle Drugs Co." and far from all else.
        List<RecalledCandidate> recalled = recallClient.recallWithSignals(company("Aigle Médicaments"));

        RecalledCandidate eagle = recalled.stream()
                .filter(c -> c.entity().entityId().equals("nm-company-eagle"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("embedding search did not recall nm-company-eagle: " + recalled));
        assertThat(eagle.semanticSimilarity()).isCloseTo(0.96, within(0.005));
        assertThat(eagle.semanticMatchedName()).isEqualTo("Eagle Drugs Co.");
        assertThat(eagle.semanticModelId()).isEqualTo("fixed-vectors-it");

        ScreeningResult result = screen(company("Aigle Médicaments"));
        CandidateMatch match = result.candidates().stream()
                .filter(c -> c.entity().entityId().equals("nm-company-eagle"))
                .findFirst()
                .orElseThrow();
        assertThat(match.nameEvidence()).anySatisfy(e -> {
            assertThat(e.channel()).isEqualTo(NameMatchChannel.SEMANTIC);
            assertThat(e.candidateToken()).isEqualTo("Eagle Drugs Co.");
            assertThat(e.detail()).contains("fixed-vectors-it");
        });
        // No distinctive word in common, so the name score is held at the soft-only cap.
        assertThat(match.nameSimilarity()).isCloseTo(0.84, within(1e-9));
    }

    @Test
    void entityLookupForTriageReturnsTheDomainDocumentWithoutDerivedFields() {
        Optional<SanctionedEntityDocument> found = recallClient.findByEntityId("nm-person-chaika");

        assertThat(found).isPresent();
        assertThat(found.get().strongNames()).containsExactly("Urij Cajka");
        assertThat(found.get().contentHash()).hasSize(64);
    }

    @Test
    void screeningResultRecordsTheRulesetThatProducedIt() {
        assertThat(screen(person("Bill Clinton")).nameMatchingRuleset()).isEqualTo(NameMatchingRuleset.VERSION);
    }

    private static void assertHeldOn(ScreeningResult result, String expectedEntityId, NameMatchChannel channel) {
        assertThat(result.status()).isEqualTo(ScreeningStatus.HELD_FOR_REVIEW);
        assertThat(result.topCandidate().entity().entityId()).isEqualTo(expectedEntityId);
        assertThat(result.topScore()).isGreaterThanOrEqualTo(0.88);
        assertThat(result.topCandidate().nameEvidence())
                .extracting(NameMatchEvidence::channel)
                .contains(channel);
    }

    private static double scoreOf(ScreeningResult result, String entityId) {
        return result.candidates().stream()
                .filter(c -> c.entity().entityId().equals(entityId))
                .mapToDouble(CandidateMatch::finalScore)
                .findFirst()
                .orElse(0.0);
    }

    private static ScreeningResult screen(ScreeningRequest request) {
        return screeningService.screen(request, MerchantPolicyConfig.safeDefaults(request.merchantId()), "it");
    }

    private static ScreeningRequest person(String name) {
        return request(name, null, EntitySchemaType.PERSON);
    }

    private static ScreeningRequest company(String name) {
        return request(null, name, EntitySchemaType.COMPANY);
    }

    private static ScreeningRequest request(String partyName, String companyName, EntitySchemaType type) {
        return new ScreeningRequest(
                UUID.randomUUID(), ConnectorType.DIRECT_API, "IT-ORDER", null,
                partyName, companyName, type,
                null, null, null, null, null, null, "buyer@example.com",
                null, null, List.of(), new BigDecimal("100.00"), null, List.of());
    }

    /**
     * Deterministic stand-in for the embedding model. The two indexed company names and one query get
     * hand-placed vectors (the query at cosine 0.96 from "Eagle Drugs Co."); every other name gets a
     * pseudo-random vector orthogonal to all of them. The test thus verifies the vector plumbing
     * (indexing, nested k-NN, score conversion) without model files and without relying on chance.
     */
    private static final class FixedVectorEmbeddingPort implements NameEmbeddingPort {

        private static final int FIRST_FREE_DIMENSION = 3;

        private static final Map<String, float[]> FIXED = Map.of(
                "Eagle Drugs Co.", new float[] {1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f},
                "Aigle Médicaments", new float[] {0.96f, 0.28f, 0f, 0f, 0f, 0f, 0f, 0f},
                "Falcon Construction LLC", new float[] {0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f});

        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public String modelId() {
            return "fixed-vectors-it";
        }

        @Override
        public int dimension() {
            return VECTOR_DIMENSION;
        }

        @Override
        public float[] embed(String name) {
            float[] fixed = FIXED.get(name);
            if (fixed != null) {
                return fixed.clone();
            }
            Random random = new Random(name.hashCode());
            float[] vector = new float[VECTOR_DIMENSION];
            double sumSquares = 0.0;
            for (int i = FIRST_FREE_DIMENSION; i < VECTOR_DIMENSION; i++) {
                vector[i] = (float) random.nextGaussian();
                sumSquares += vector[i] * vector[i];
            }
            float norm = (float) Math.sqrt(sumSquares);
            for (int i = FIRST_FREE_DIMENSION; i < VECTOR_DIMENSION; i++) {
                vector[i] /= norm;
            }
            return vector;
        }
    }
}
