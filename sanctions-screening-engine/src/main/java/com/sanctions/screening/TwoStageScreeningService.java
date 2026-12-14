package com.sanctions.screening;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.compliance.WhitelistEntry;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import com.sanctions.domain.spi.WhitelistPort;
import com.sanctions.matching.NameMatchingRuleset;
import com.sanctions.screening.geo.SanctionedTerritoryEvaluator;
import com.sanctions.screening.geo.SanctionedTerritoryEvaluator.TerritoryEvaluation;
import com.sanctions.screening.recall.CandidateRecallPort;
import com.sanctions.screening.recall.RecalledCandidate;
import com.sanctions.screening.scoring.DeterministicScoringEngine;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Orchestrates the complete deterministic Two-Stage Sanctions Screening pipeline:
 * <ol>
 *   <li><b>Stage 0</b>: Comprehensive sanctioned territory &amp; IP geolocation pre-check
 *       ({@code Crimea}, {@code Donetsk}, {@code Luhansk}, {@code IR}, {@code KP}, {@code CU}).</li>
 *   <li><b>Stage 1</b>: High-recall OpenSearch query against {@code sanctions_entities_live} (top 75).</li>
 *   <li><b>Stage 2</b>: Deterministic scoring (Hard Unique ID override, composite JW/TSR/Phonetic,
 *       contextual deltas, corroborated {@code weakAlias} rule), transshipment hub diversion risk,
 *       and optional delta-aware whitelist check.</li>
 * </ol>
 */
@Service
public class TwoStageScreeningService {

    public static final String UNKNOWN_DATASET_VERSION = "live";

    private final SanctionedTerritoryEvaluator territoryEvaluator;
    private final CandidateRecallPort recallPort;
    private final DeterministicScoringEngine scoringEngine;
    private final WhitelistPort whitelistPort;

    @Autowired
    public TwoStageScreeningService(
            SanctionedTerritoryEvaluator territoryEvaluator,
            CandidateRecallPort recallPort,
            DeterministicScoringEngine scoringEngine,
            @Autowired(required = false) @Nullable WhitelistPort whitelistPort
    ) {
        this.territoryEvaluator = Objects.requireNonNull(territoryEvaluator, "territoryEvaluator must not be null");
        this.recallPort = Objects.requireNonNull(recallPort, "recallPort must not be null");
        this.scoringEngine = Objects.requireNonNull(scoringEngine, "scoringEngine must not be null");
        this.whitelistPort = whitelistPort;
    }

    public ScreeningResult screen(ScreeningRequest request) {
        MerchantPolicyConfig policy = MerchantPolicyConfig.safeDefaults(request.merchantId());
        return screen(request, policy, UNKNOWN_DATASET_VERSION);
    }

    public ScreeningResult screen(
            ScreeningRequest request,
            MerchantPolicyConfig policyConfig,
            String datasetVersionId
    ) {
        Objects.requireNonNull(request, "request must not be null");
        MerchantPolicyConfig effectivePolicy = policyConfig != null
                ? policyConfig
                : MerchantPolicyConfig.safeDefaults(request.merchantId());
        String effectiveDatasetVersion = (datasetVersionId == null || datasetVersionId.isBlank())
                ? UNKNOWN_DATASET_VERSION
                : datasetVersionId;

        UUID screeningEventId = UUID.randomUUID();

        // Stage 0: Comprehensively sanctioned territory & IP geo pre-check
        TerritoryEvaluation territoryEval = territoryEvaluator.evaluate(request);
        if (territoryEval.sanctionedTerritoryHit()) {
            return new ScreeningResult(
                    screeningEventId,
                    effectiveDatasetVersion,
                    ScreeningStatus.HELD_SANCTIONED_TERRITORY,
                    1.00,
                    null,
                    List.of(),
                    true,
                    territoryEval.reason(),
                    TransshipmentRiskLevel.HIGH,
                    0L,
                    0L,
                    Instant.now()
            );
        }

        // Stage 1: High-recall OpenSearch lookup
        long stage1StartNs = System.nanoTime();
        List<RecalledCandidate> recalled = recallPort.recallWithSignals(request);
        long stage1LatencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stage1StartNs);

        // Stage 2: Deterministic scoring & ranking
        long stage2StartNs = System.nanoTime();
        String resolvedIpCountry = territoryEval.resolvedIpLocation() != null
                ? territoryEval.resolvedIpLocation().countryIsoCode()
                : null;

        List<CandidateMatch> scoredCandidates = recalled.stream()
                .map(candidate -> scoringEngine.score(request, candidate, resolvedIpCountry))
                .sorted(Comparator.comparingDouble(CandidateMatch::finalScore).reversed())
                .toList();

        CandidateMatch topCandidate = scoredCandidates.isEmpty() ? null : scoredCandidates.getFirst();
        double topScore = topCandidate == null ? 0.0 : topCandidate.finalScore();

        List<String> topCandidateCountries = topCandidate != null
                ? topCandidate.entity().countries()
                : List.of();
        TransshipmentRiskLevel transshipmentRisk = territoryEvaluator.evaluateTransshipmentRisk(
                request,
                territoryEval.resolvedIpLocation(),
                topCandidateCountries
        );

        ScreeningStatus status;
        if (topCandidate != null && topScore >= effectivePolicy.matchThreshold()) {
            if (isWhitelisted(request, topCandidate.entity().canonicalId())) {
                status = ScreeningStatus.WHITELISTED;
            } else {
                status = ScreeningStatus.HELD_FOR_REVIEW;
            }
        } else {
            status = ScreeningStatus.CLEARED;
        }

        long stage2LatencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stage2StartNs);

        return new ScreeningResult(
                screeningEventId,
                effectiveDatasetVersion,
                status,
                topScore,
                topCandidate,
                scoredCandidates,
                false,
                null,
                transshipmentRisk,
                stage1LatencyMs,
                stage2LatencyMs,
                Instant.now(),
                NameMatchingRuleset.VERSION
        );
    }

    /**
     * Computes a deterministic SHA-256 counterparty fingerprint for delta-aware whitelist lookups.
     */
    public static String computePartyFingerprintHash(ScreeningRequest request) {
        String normParty = DeterministicScoringEngine.normalizeNameForScoring(request.partyName(), false);
        String normCompany = DeterministicScoringEngine.normalizeNameForScoring(request.companyName(), true);
        String country = request.shippingCountry() != null
                ? request.shippingCountry().trim().toUpperCase(Locale.ROOT)
                : "";
        String email = request.email() != null ? request.email().trim().toLowerCase(Locale.ROOT) : "";
        String canonical = normParty + "|" + normCompany + "|" + country + "|" + email;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private boolean isWhitelisted(ScreeningRequest request, String matchedCanonicalId) {
        if (whitelistPort == null || request.merchantId() == null || matchedCanonicalId == null) {
            return false;
        }
        String fingerprintHash = computePartyFingerprintHash(request);
        Optional<WhitelistEntry> entry = whitelistPort.findValidEntry(
                request.merchantId(), fingerprintHash, matchedCanonicalId);
        return entry.map(WhitelistEntry::isValid).orElse(false);
    }
}
