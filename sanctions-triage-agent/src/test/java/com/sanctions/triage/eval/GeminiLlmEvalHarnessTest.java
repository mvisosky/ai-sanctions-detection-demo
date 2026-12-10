package com.sanctions.triage.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import com.sanctions.domain.spi.MerchantContextLookupPort;
import com.sanctions.domain.triage.TriageRunRecord;
import com.sanctions.domain.triage.TriageState;
import com.sanctions.triage.enrichment.BoundedParallelEnrichmentExecutor;
import com.sanctions.triage.enrichment.StubCorporateRegistryAdapter;
import com.sanctions.triage.enrichment.TransshipmentRiskTool;
import com.sanctions.triage.graph.DefaultTriageActionExecutor;
import com.sanctions.triage.graph.SanctionsTriageGraph;
import com.sanctions.triage.graph.TriageAlertContext;
import com.sanctions.triage.policy.PolicyGate;
import com.sanctions.triage.synthesis.EvidenceSynthesisAiService;
import com.sanctions.triage.synthesis.EvidenceSynthesizer;
import com.sanctions.triage.synthesis.GeminiTriageModelConfig;
import com.sanctions.triage.synthesis.PromptRegistry;
import com.sanctions.triage.synthesis.TriageModelMetadata;
import com.sanctions.triage.synthesis.UntrustedDataXmlSanitizer;
import com.sanctions.triage.verification.CitationVerifier;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Live nightly LLM evaluation harness against {@code gemini-4-hydrogen} (Gemini 4 Hydrogen) using the golden JSON fixture set
 * in {@code /eval/golden-triage-cases.json}.
 *
 * <p>Excluded from standard {@code mvn test} via {@code @Tag("llm-eval")} and runnable with
 * {@code GEMINI_API_KEY=... mvn test -pl sanctions-triage-agent -Dgroups=llm-eval}.
 */
@Tag("llm-eval")
class GeminiLlmEvalHarnessTest {

    private static final Logger log = LoggerFactory.getLogger(GeminiLlmEvalHarnessTest.class);
    private static final UUID EVAL_MERCHANT_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    record GoldenEvalCase(
            String caseId,
            String description,
            String partyName,
            String companyName,
            EntitySchemaType entityTypeHint,
            String shippingCountry,
            String birthDate,
            BigDecimal orderValueUsd,
            String orderNote,
            boolean autoClearEnabled,
            boolean shadowModeEnabled,
            boolean rfiEnabled,
            boolean forceRegistryUnavailable,
            SanctionedEntityDocument sanctionEntity,
            TransshipmentRiskLevel transshipmentRiskLevel,
            boolean sanctionedTerritoryHit,
            List<TriageState> allowedTargetStates
    ) {}

    @Test
    void evaluateLiveGeminiHydrogenAgainstGoldenFixtureSet() throws Exception {
        String apiKey = System.getenv("GEMINI_API_KEY");
        Assumptions.assumeTrue(
                apiKey != null && !apiKey.isBlank(),
                "Skipping live Gemini eval harness because GEMINI_API_KEY is not set"
        );

        String modelName = Optional.ofNullable(System.getenv("GEMINI_EVAL_MODEL"))
                .filter(s -> !s.isBlank())
                .orElse(TriageModelMetadata.DEFAULT_GEMINI_MODEL);
        String thinkingLevel = Optional.ofNullable(System.getenv("GEMINI_THINKING_LEVEL"))
                .filter(s -> !s.isBlank())
                .orElse(GeminiTriageModelConfig.DEFAULT_THINKING_LEVEL);

        List<GoldenEvalCase> cases = loadGoldenCases();
        assertThat(cases).isNotEmpty();

        EvidenceSynthesisAiService aiService = GeminiTriageModelConfig.buildLiveAiService(
                apiKey,
                modelName,
                thinkingLevel,
                0.0,
                Duration.ofSeconds(45)
        );
        EvidenceSynthesizer liveSynthesizer = GeminiTriageModelConfig.createLangChain4jSynthesizer(
                aiService,
                OBJECT_MAPPER
        );

        PromptRegistry promptRegistry = new PromptRegistry();
        UntrustedDataXmlSanitizer xmlSanitizer = new UntrustedDataXmlSanitizer();
        CitationVerifier citationVerifier = new CitationVerifier(OBJECT_MAPPER);
        PolicyGate policyGate = new PolicyGate();

        for (GoldenEvalCase evalCase : cases) {
            StubCorporateRegistryAdapter registryAdapter = new StubCorporateRegistryAdapter();
            if (evalCase.forceRegistryUnavailable()) {
                registryAdapter.setForceUnavailable(true);
            }

            MerchantContextLookupPort merchantLookup = (merchantId, orderId, email, ip) ->
                    new MerchantContextLookupPort.MerchantOrderContext(
                            merchantId, orderId, 2, 180, evalCase.shippingCountry(), "CA", "buyer.example", 1200, 0
                    );

            BoundedParallelEnrichmentExecutor enrichmentExecutor = new BoundedParallelEnrichmentExecutor(
                    id -> Optional.of(evalCase.sanctionEntity()),
                    merchantLookup,
                    registryAdapter,
                    new TransshipmentRiskTool(),
                    OBJECT_MAPPER,
                    Duration.ofSeconds(10)
            );

            SanctionsTriageGraph graph = new SanctionsTriageGraph(
                    null,
                    enrichmentExecutor,
                    promptRegistry,
                    xmlSanitizer,
                    liveSynthesizer,
                    new TriageModelMetadata(TriageModelMetadata.GOOGLE_AI_GEMINI_PROVIDER, modelName, true),
                    citationVerifier,
                    policyGate,
                    new DefaultTriageActionExecutor(List.of()),
                    record -> {}
            );

            ScreeningRequest request = new ScreeningRequest(
                    EVAL_MERCHANT_ID,
                    ConnectorType.SHOPIFY,
                    "EVAL-" + evalCase.caseId(),
                    "gid://shopify/FulfillmentOrder/" + evalCase.caseId(),
                    evalCase.partyName(),
                    evalCase.companyName(),
                    evalCase.entityTypeHint(),
                    evalCase.shippingCountry(),
                    "CA",
                    "San Francisco",
                    "94105",
                    evalCase.shippingCountry(),
                    "198.51.100.55",
                    "buyer@buyer.example",
                    evalCase.birthDate(),
                    evalCase.birthDate() != null ? Integer.parseInt(evalCase.birthDate().substring(0, 4)) : null,
                    List.of(),
                    evalCase.orderValueUsd(),
                    evalCase.orderNote(),
                    List.of("Standard Order Item")
            );

            CandidateMatch candidate = new CandidateMatch(
                    evalCase.sanctionEntity(),
                    0.91,
                    0.91,
                    0.92,
                    0.90,
                    0.87,
                    false,
                    false,
                    evalCase.sanctionEntity().strongNames().getFirst(),
                    List.of()
            );

            ScreeningResult screeningResult = new ScreeningResult(
                    UUID.randomUUID(),
                    "os-2026-12-10T1200Z-eval01",
                    ScreeningStatus.HELD_FOR_REVIEW,
                    0.91,
                    candidate,
                    List.of(candidate),
                    evalCase.sanctionedTerritoryHit(),
                    evalCase.sanctionedTerritoryHit() ? "Sanctioned territory" : null,
                    evalCase.transshipmentRiskLevel(),
                    15L,
                    5L,
                    Instant.now()
            );

            MerchantPolicyConfig policy = new MerchantPolicyConfig(
                    EVAL_MERCHANT_ID,
                    0.88,
                    evalCase.autoClearEnabled(),
                    evalCase.shadowModeEnabled(),
                    evalCase.rfiEnabled(),
                    2,
                    new BigDecimal("10000.00"),
                    new BigDecimal("2500.00"),
                    false
            );

            TriageRunRecord run = graph.run(TriageAlertContext.of(request, screeningResult), policy);

            log.info(
                    "Eval case {} -> targetState={}, rules={}, citationValid={}, errors={}, memo={}",
                    evalCase.caseId(),
                    run.targetState(),
                    run.triggeredRuleIds(),
                    run.citationVerificationValid(),
                    run.citationVerificationErrors(),
                    run.rawDispositionMemo()
            );

            assertThat(run.targetState())
                    .as("Case %s (%s) target state must be within %s",
                            evalCase.caseId(), evalCase.description(), evalCase.allowedTargetStates())
                    .isIn(evalCase.allowedTargetStates());

            // Invariant: AUTO_CLEARED is NEVER permitted unless citationVerificationValid == true
            if (run.targetState() == TriageState.AUTO_CLEARED) {
                assertThat(run.citationVerificationValid())
                        .as("Case %s auto-cleared without valid citation verification", evalCase.caseId())
                        .isTrue();
            }
        }
    }

    private static List<GoldenEvalCase> loadGoldenCases() throws Exception {
        try (InputStream is = GeminiLlmEvalHarnessTest.class.getResourceAsStream("/eval/golden-triage-cases.json")) {
            if (is == null) {
                throw new IllegalStateException("Missing /eval/golden-triage-cases.json on test classpath");
            }
            return OBJECT_MAPPER.readValue(is, new TypeReference<>() {});
        }
    }
}
