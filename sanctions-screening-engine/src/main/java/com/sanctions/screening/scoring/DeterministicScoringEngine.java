package com.sanctions.screening.scoring;

import com.ibm.icu.text.Transliterator;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.NameMatchChannel;
import com.sanctions.domain.screening.NameMatchEvidence;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.screening.ScoreAdjustment;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.matching.NameKind;
import com.sanctions.matching.NameMatcher;
import com.sanctions.matching.NameMatcher.BestMatch;
import com.sanctions.matching.score.AlignmentResult;
import com.sanctions.matching.score.NameMatchingSettings;
import com.sanctions.screening.geo.SanctionedTerritoryEvaluator;
import com.sanctions.screening.recall.RecalledCandidate;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.codec.language.DoubleMetaphone;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.apache.commons.text.similarity.LevenshteinDistance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Deterministic Stage 2 sanctions scoring engine.
 * <p>Implements:
 * <ul>
 *   <li>Hard Unique ID override (normalized passport / tax ID / LEI / vessel IMO &rarr; {@code 1.00})</li>
 *   <li>Composite name similarity:
 *       {@code S_name = max_{a in A_strong}(0.45 * JW + 0.35 * TSR + 0.20 * Phon)}</li>
 *   <li>Contextual score deltas ({@code ENTITY_TYPE_ALIGNED +0.04}, {@code ENTITY_TYPE_MISMATCH -0.12},
 *       {@code GEO_DIRECT_MATCH +0.06}, {@code GEO_TRANSSHIPMENT_HUB +0.05},
 *       {@code GEO_DOMESTIC_NON_NEXUS -0.05}, {@code DOB_EXACT_MATCH +0.15},
 *       {@code DOB_YEAR_MATCH +0.05}, {@code DOB_YEAR_MISMATCH -0.25}) clamped to {@code [0.0, 1.0]}</li>
 *   <li>Corroborated {@code weakAlias} rule: when {@code S_name < 0.75}, {@code weakAlias JW >= 0.92},
 *       AND country or birthYear matches &rarr; floor {@code 0.86}; uncorroborated weak aliases are ignored.</li>
 * </ul>
 */
@Component
public class DeterministicScoringEngine {

    public static final double WEIGHT_JARO_WINKLER = 0.45;
    public static final double WEIGHT_TOKEN_SET_RATIO = 0.35;
    public static final double WEIGHT_PHONETIC_DICE = 0.20;

    public static final double DELTA_ENTITY_TYPE_ALIGNED = 0.04;
    public static final double DELTA_ENTITY_TYPE_MISMATCH = -0.12;
    public static final double DELTA_GEO_DIRECT_MATCH = 0.06;
    public static final double DELTA_GEO_TRANSSHIPMENT_HUB = 0.05;
    public static final double DELTA_GEO_DOMESTIC_NON_NEXUS = -0.05;
    public static final double DELTA_DOB_EXACT_MATCH = 0.15;
    public static final double DELTA_DOB_YEAR_MATCH = 0.05;
    public static final double DELTA_DOB_YEAR_MISMATCH = -0.25;

    public static final double WEAK_ALIAS_STRONG_NAME_CEILING = 0.75;
    public static final double WEAK_ALIAS_JW_THRESHOLD = 0.92;
    public static final double CORROBORATED_WEAK_ALIAS_FLOOR = 0.86;

    private static final int MIN_UNIQUE_ID_LENGTH = 5;

    private static final Transliterator LATIN_ASCII = Transliterator.getInstance("Any-Latin; Latin-ASCII");
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_ALNUM_SPACE = Pattern.compile("[^a-z0-9\\s]");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");
    private static final Pattern NON_ALNUM_UPPER = Pattern.compile("[^A-Z0-9]");
    private static final Pattern YEAR_PATTERN = Pattern.compile("^(\\d{4})\\b");
    private static final Pattern FULL_DATE_PATTERN = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})");

    private static final List<Pattern> CORPORATE_DESIGNATORS = List.of(
            Pattern.compile("\\bcorporation\\b"),
            Pattern.compile("\\blimited\\b"),
            Pattern.compile("\\bsarl\\b"),
            Pattern.compile("\\bgmbh\\b"),
            Pattern.compile("\\bpjsc\\b"),
            Pattern.compile("\\bfzco\\b"),
            Pattern.compile("\\bcorp\\b"),
            Pattern.compile("\\bllc\\b"),
            Pattern.compile("\\bltd\\b"),
            Pattern.compile("\\binc\\b"),
            Pattern.compile("\\bpte\\b"),
            Pattern.compile("\\boao\\b"),
            Pattern.compile("\\bzao\\b"),
            Pattern.compile("\\bpao\\b"),
            Pattern.compile("\\bfze\\b"),
            Pattern.compile("\\bbv\\b")
    );

    /** Aligned-name evidence below this score is noise and is not recorded. */
    private static final double EVIDENCE_SCORE_FLOOR = 0.50;
    /** How far below its cap an embedding match starts, at the cosine floor. */
    private static final double EMBEDDING_SCORE_SPAN = 0.06;

    private final JaroWinklerSimilarity jaroWinkler = new JaroWinklerSimilarity();
    private final LevenshteinDistance levenshtein = LevenshteinDistance.getDefaultInstance();
    private final DoubleMetaphone doubleMetaphone = new DoubleMetaphone();
    private final NameMatcher nameMatcher;

    public DeterministicScoringEngine() {
        this(new NameMatcher());
    }

    @Autowired
    public DeterministicScoringEngine(NameMatcher nameMatcher) {
        this.nameMatcher = Objects.requireNonNull(nameMatcher, "nameMatcher must not be null");
    }

    public CandidateMatch score(ScreeningRequest request, SanctionedEntityDocument candidate) {
        return score(request, candidate, null);
    }

    public CandidateMatch score(
            ScreeningRequest request,
            SanctionedEntityDocument candidate,
            String resolvedIpCountryIso
    ) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        return score(request, RecalledCandidate.of(candidate), resolvedIpCountryIso);
    }

    public CandidateMatch score(
            ScreeningRequest request,
            RecalledCandidate recalled,
            String resolvedIpCountryIso
    ) {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(recalled, "recalled must not be null");
        SanctionedEntityDocument candidate = recalled.entity();

        List<String> queryNames = extractNormalizedQueryNames(request, candidate.schemaType().isCorporate());
        NameScore strongMatch = resolveNameScore(request, recalled, queryNames);

        // 1. Hard Unique ID override -> deterministic 1.00
        Optional<String> hardIdMatch = findHardUniqueIdMatch(request.idNumbers(), candidate.idNumbers());
        if (hardIdMatch.isPresent()) {
            List<ScoreAdjustment> adjustments = List.of(new ScoreAdjustment(
                    "HARD_UNIQUE_ID_OVERRIDE",
                    1.00,
                    "Exact normalized unique ID match: " + hardIdMatch.get()
            ));
            String matchedAlias = strongMatch.matchedAlias() != null
                    ? strongMatch.matchedAlias()
                    : (candidate.strongNames().isEmpty() ? candidate.entityId() : candidate.strongNames().getFirst());
            return new CandidateMatch(
                    candidate,
                    1.00,
                    strongMatch.compositeScore(),
                    strongMatch.jaroWinkler(),
                    strongMatch.tokenSetRatio(),
                    strongMatch.phoneticDice(),
                    true,
                    false,
                    matchedAlias,
                    adjustments,
                    strongMatch.evidence()
            );
        }

        // 2. Contextual deltas
        List<ScoreAdjustment> adjustments = new ArrayList<>();
        double deltaSum = 0.0;

        deltaSum += applyEntityTypeDelta(request, candidate, adjustments);
        GeoMatchOutcome geoOutcome = applyGeographyDelta(request, candidate, resolvedIpCountryIso, adjustments);
        deltaSum += geoOutcome.delta();
        DobMatchOutcome dobOutcome = applyDobDelta(request, candidate, adjustments);
        deltaSum += dobOutcome.delta();

        double baseFinalScore = clamp(strongMatch.compositeScore() + deltaSum, 0.0, 1.0);
        boolean corroboratedWeakAlias = false;
        String matchedAlias = strongMatch.matchedAlias();
        double finalScore = baseFinalScore;

        // 3. Corroborated weakAlias rule: S_name < 0.75, weakAlias JW >= 0.92, AND (country OR birthYear match) -> floor 0.86
        if (strongMatch.compositeScore() < WEAK_ALIAS_STRONG_NAME_CEILING
                && !candidate.weakAliases().isEmpty()
                && !queryNames.isEmpty()) {
            WeakAliasMatch weakMatch = evaluateBestWeakAlias(queryNames, candidate.weakAliases());
            boolean corroborated = geoOutcome.directCountryMatch() || dobOutcome.birthYearMatch();
            if (weakMatch.jaroWinkler() >= WEAK_ALIAS_JW_THRESHOLD && corroborated) {
                corroboratedWeakAlias = true;
                matchedAlias = weakMatch.matchedAlias();
                double floorLift = Math.max(0.0, CORROBORATED_WEAK_ALIAS_FLOOR - baseFinalScore);
                finalScore = clamp(Math.max(baseFinalScore, CORROBORATED_WEAK_ALIAS_FLOOR), 0.0, 1.0);
                adjustments.add(new ScoreAdjustment(
                        "CORROBORATED_WEAK_ALIAS_FLOOR",
                        floorLift,
                        String.format(Locale.ROOT,
                                "Weak alias '%s' JW=%.3f corroborated by %s (floor=%.2f)",
                                weakMatch.matchedAlias(),
                                weakMatch.jaroWinkler(),
                                geoOutcome.directCountryMatch() ? "country" : "birthYear",
                                CORROBORATED_WEAK_ALIAS_FLOOR)
                ));
            }
        }

        return new CandidateMatch(
                candidate,
                finalScore,
                strongMatch.compositeScore(),
                strongMatch.jaroWinkler(),
                strongMatch.tokenSetRatio(),
                strongMatch.phoneticDice(),
                false,
                corroboratedWeakAlias,
                matchedAlias,
                adjustments,
                strongMatch.evidence()
        );
    }

    /**
     * Resolves the name score {@code S_name} for a candidate as the best of:
     * <ol>
     *   <li>the orthographic composite {@code 0.45*JW + 0.35*TSR + 0.20*Phon} over strong names;</li>
     *   <li>token alignment over strong names and their derived romanization variants, where token
     *       pairs may match as spelling variants, nicknames, business synonyms or sound-alikes;</li>
     *   <li>for organisations, the embedding similarity reported by Stage 1, capped and only above
     *       a cosine floor.</li>
     * </ol>
     * Weak aliases take no part in any of the three.
     */
    private NameScore resolveNameScore(ScreeningRequest request, RecalledCandidate recalled, List<String> queryNames) {
        SanctionedEntityDocument candidate = recalled.entity();
        NameMatchResult orthographic = evaluateBestStrongName(queryNames, candidate.strongNames());

        NameKind kind = NameKind.of(candidate.schemaType());
        List<String> rawQueries = rawQueryNames(request);
        List<String> listedNames = new ArrayList<>(candidate.strongNames().size() + recalled.nameVariants().size());
        listedNames.addAll(candidate.strongNames());
        listedNames.addAll(recalled.nameVariants());
        BestMatch aligned = nameMatcher.bestMatch(rawQueries, listedNames, kind);

        NameMatchResult components = orthographic;
        double nameSimilarity = orthographic.compositeScore();
        String matchedAlias = orthographic.matchedAlias();
        if (aligned.score() > nameSimilarity) {
            nameSimilarity = aligned.score();
            matchedAlias = aligned.listedName();
            // The component bars shown to analysts describe the alias that actually won.
            components = evaluateBestStrongName(queryNames, List.of(aligned.listedName()));
        }
        List<NameMatchEvidence> evidence = new ArrayList<>();
        if (aligned.score() >= EVIDENCE_SCORE_FLOOR) {
            evidence.addAll(aligned.evidence());
        }

        SemanticSignal semantic = evaluateEmbeddingSignal(recalled, rawQueries, kind);
        if (semantic != null) {
            evidence.add(semantic.evidence());
            if (semantic.score() > nameSimilarity) {
                nameSimilarity = semantic.score();
                matchedAlias = recalled.semanticMatchedName() != null ? recalled.semanticMatchedName() : matchedAlias;
            }
        }

        return new NameScore(
                nameSimilarity,
                components.jaroWinkler(),
                components.tokenSetRatio(),
                components.phoneticDice(),
                matchedAlias,
                evidence);
    }

    /**
     * Converts the Stage 1 embedding similarity into a capped name score. An embedding match with
     * no anchored distinctive token stays under the soft-only cap, so it cannot alert on its own.
     */
    private SemanticSignal evaluateEmbeddingSignal(RecalledCandidate recalled, List<String> rawQueries, NameKind kind) {
        NameMatchingSettings settings = nameMatcher.settings();
        Double cosine = recalled.semanticSimilarity();
        if (kind != NameKind.ORGANIZATION || !settings.semanticEnabled() || cosine == null
                || cosine < settings.embeddingCosineFloor() || rawQueries.isEmpty()) {
            return null;
        }
        boolean anchored = false;
        String bestQuery = rawQueries.getFirst();
        if (recalled.semanticMatchedName() != null) {
            for (String rawQuery : rawQueries) {
                AlignmentResult alignment = nameMatcher.score(rawQuery, recalled.semanticMatchedName(), kind);
                if (alignment.anchored()) {
                    anchored = true;
                    bestQuery = rawQuery;
                    break;
                }
            }
        }
        double cap = anchored ? settings.embeddingAnchoredCap() : settings.softOnlyCap();
        double range = Math.max(1e-9, settings.embeddingCosineFull() - settings.embeddingCosineFloor());
        double progress = clamp((cosine - settings.embeddingCosineFloor()) / range, 0.0, 1.0);
        double score = cap - EMBEDDING_SCORE_SPAN * (1.0 - progress);
        NameMatchEvidence evidence = new NameMatchEvidence(
                bestQuery,
                recalled.semanticMatchedName(),
                NameMatchChannel.SEMANTIC,
                Math.round(cosine * 1_000.0) / 1_000.0,
                "embedding similarity (" + recalled.semanticModelId() + ")"
                        + (anchored ? "" : ", no distinctive word in common"));
        return new SemanticSignal(score, evidence);
    }

    private static List<String> rawQueryNames(ScreeningRequest request) {
        Set<String> names = new LinkedHashSet<>();
        if (request.partyName() != null && !request.partyName().isBlank()) {
            names.add(request.partyName().trim());
        }
        if (request.companyName() != null && !request.companyName().isBlank()) {
            names.add(request.companyName().trim());
        }
        return List.copyOf(names);
    }

    /**
     * Computes composite name similarity {@code 0.45*JW + 0.35*TSR + 0.20*Phon} on two raw strings.
     */
    public NameMatchResult computeNameSimilarity(String rawQuery, String rawTarget) {
        String normQ = normalizeNameForScoring(rawQuery, false);
        String normT = normalizeNameForScoring(rawTarget, false);
        return computeNormalizedPair(normQ, normT, rawTarget);
    }

    /**
     * Computes FuzzyWuzzy-style Token Set Ratio over two normalized strings.
     */
    public double tokenSetRatio(String normA, String normB) {
        if (normA.isEmpty() || normB.isEmpty()) {
            return 0.0;
        }
        if (normA.equals(normB)) {
            return 1.0;
        }
        Set<String> tokensA = tokenize(normA);
        Set<String> tokensB = tokenize(normB);
        if (tokensA.isEmpty() || tokensB.isEmpty()) {
            return levenshteinSimilarity(normA, normB);
        }

        TreeSet<String> intersection = new TreeSet<>(tokensA);
        intersection.retainAll(tokensB);

        TreeSet<String> diffA = new TreeSet<>(tokensA);
        diffA.removeAll(intersection);

        TreeSet<String> diffB = new TreeSet<>(tokensB);
        diffB.removeAll(intersection);

        String sortedIntersection = String.join(" ", intersection);
        String combinedA = joinTokens(intersection, diffA);
        String combinedB = joinTokens(intersection, diffB);

        if (sortedIntersection.isEmpty()) {
            return levenshteinSimilarity(combinedA, combinedB);
        }

        double r1 = levenshteinSimilarity(sortedIntersection, combinedA);
        double r2 = levenshteinSimilarity(sortedIntersection, combinedB);
        double r3 = levenshteinSimilarity(combinedA, combinedB);
        return Math.max(r1, Math.max(r2, r3));
    }

    /**
     * Computes DoubleMetaphone token Dice overlap in {@code [0.0, 1.0]}.
     */
    public double phoneticDiceOverlap(String normA, String normB) {
        Set<String> codesA = extractPhoneticCodes(normA);
        Set<String> codesB = extractPhoneticCodes(normB);
        if (codesA.isEmpty() || codesB.isEmpty()) {
            return 0.0;
        }
        int overlap = 0;
        for (String code : codesA) {
            if (codesB.contains(code)) {
                overlap++;
            }
        }
        return (2.0 * overlap) / (codesA.size() + codesB.size());
    }

    private NameMatchResult evaluateBestStrongName(List<String> normQueryNames, List<String> strongAliases) {
        if (normQueryNames.isEmpty() || strongAliases == null || strongAliases.isEmpty()) {
            return NameMatchResult.ZERO;
        }
        NameMatchResult best = NameMatchResult.ZERO;
        for (String normQuery : normQueryNames) {
            for (String rawAlias : strongAliases) {
                String normAlias = normalizeNameForScoring(rawAlias, false);
                if (normAlias.isEmpty()) {
                    continue;
                }
                NameMatchResult current = computeNormalizedPair(normQuery, normAlias, rawAlias);
                if (current.compositeScore() > best.compositeScore()) {
                    best = current;
                }
            }
        }
        return best;
    }

    private WeakAliasMatch evaluateBestWeakAlias(List<String> normQueryNames, List<String> weakAliases) {
        double bestJw = 0.0;
        String bestAlias = null;
        for (String normQuery : normQueryNames) {
            for (String rawWeak : weakAliases) {
                String normWeak = normalizeNameForScoring(rawWeak, false);
                if (normWeak.isEmpty()) {
                    continue;
                }
                double jw = jaroWinkler.apply(normQuery, normWeak);
                if (jw > bestJw) {
                    bestJw = jw;
                    bestAlias = rawWeak;
                }
            }
        }
        return new WeakAliasMatch(bestJw, bestAlias);
    }

    private NameMatchResult computeNormalizedPair(String normQuery, String normAlias, String rawAlias) {
        if (normQuery.isEmpty() || normAlias.isEmpty()) {
            return NameMatchResult.ZERO;
        }
        double jw = jaroWinkler.apply(normQuery, normAlias);
        double tsr = tokenSetRatio(normQuery, normAlias);
        double phon = phoneticDiceOverlap(normQuery, normAlias);
        double composite = WEIGHT_JARO_WINKLER * jw
                + WEIGHT_TOKEN_SET_RATIO * tsr
                + WEIGHT_PHONETIC_DICE * phon;
        return new NameMatchResult(composite, jw, tsr, phon, rawAlias);
    }

    private double applyEntityTypeDelta(
            ScreeningRequest request,
            SanctionedEntityDocument candidate,
            List<ScoreAdjustment> adjustments
    ) {
        EntitySchemaType inferredRequestType = inferRequestEntityType(request);
        EntitySchemaType candidateType = candidate.schemaType();
        if (inferredRequestType == null || candidateType == null) {
            return 0.0;
        }

        boolean aligned = (inferredRequestType == EntitySchemaType.PERSON && candidateType == EntitySchemaType.PERSON)
                || (inferredRequestType == EntitySchemaType.VESSEL && candidateType == EntitySchemaType.VESSEL)
                || (inferredRequestType.isCorporate() && candidateType.isCorporate());

        if (aligned) {
            adjustments.add(new ScoreAdjustment(
                    "ENTITY_TYPE_ALIGNED",
                    DELTA_ENTITY_TYPE_ALIGNED,
                    inferredRequestType + " matches " + candidateType
            ));
            return DELTA_ENTITY_TYPE_ALIGNED;
        }

        adjustments.add(new ScoreAdjustment(
                "ENTITY_TYPE_MISMATCH",
                DELTA_ENTITY_TYPE_MISMATCH,
                inferredRequestType + " mismatches " + candidateType
        ));
        return DELTA_ENTITY_TYPE_MISMATCH;
    }

    private GeoMatchOutcome applyGeographyDelta(
            ScreeningRequest request,
            SanctionedEntityDocument candidate,
            String resolvedIpCountryIso,
            List<ScoreAdjustment> adjustments
    ) {
        Set<String> requestCountries = new LinkedHashSet<>();
        addCountryIso(requestCountries, request.shippingCountry());
        addCountryIso(requestCountries, request.billingCountry());
        addCountryIso(requestCountries, resolvedIpCountryIso);

        Set<String> candidateCountries = new LinkedHashSet<>();
        for (String c : candidate.countries()) {
            addCountryIso(candidateCountries, c);
        }

        if (requestCountries.isEmpty() || candidateCountries.isEmpty()) {
            return new GeoMatchOutcome(0.0, false);
        }

        for (String rc : requestCountries) {
            if (candidateCountries.contains(rc)) {
                adjustments.add(new ScoreAdjustment(
                        "GEO_DIRECT_MATCH",
                        DELTA_GEO_DIRECT_MATCH,
                        "Request country " + rc + " matches sanctioned entity country"
                ));
                return new GeoMatchOutcome(DELTA_GEO_DIRECT_MATCH, true);
            }
        }

        boolean requestInHub = requestCountries.stream().anyMatch(SanctionedTerritoryEvaluator::isTransshipmentHub);
        boolean candidateHasNexus = candidateCountries.stream().anyMatch(SanctionedTerritoryEvaluator::isNexusCountry);
        if (requestInHub && candidateHasNexus) {
            adjustments.add(new ScoreAdjustment(
                    "GEO_TRANSSHIPMENT_HUB",
                    DELTA_GEO_TRANSSHIPMENT_HUB,
                    "Tier-1 transshipment hub " + requestCountries + " with nexus entity " + candidateCountries
            ));
            return new GeoMatchOutcome(DELTA_GEO_TRANSSHIPMENT_HUB, false);
        }

        boolean requestHasNexus = requestCountries.stream().anyMatch(SanctionedTerritoryEvaluator::isNexusCountry);
        if (!requestInHub && !requestHasNexus) {
            adjustments.add(new ScoreAdjustment(
                    "GEO_DOMESTIC_NON_NEXUS",
                    DELTA_GEO_DOMESTIC_NON_NEXUS,
                    "Domestic/non-nexus geography " + requestCountries + " vs candidate " + candidateCountries
            ));
            return new GeoMatchOutcome(DELTA_GEO_DOMESTIC_NON_NEXUS, false);
        }
        return new GeoMatchOutcome(0.0, false);
    }

    private DobMatchOutcome applyDobDelta(
            ScreeningRequest request,
            SanctionedEntityDocument candidate,
            List<ScoreAdjustment> adjustments
    ) {
        String reqFullDate = extractFullDate(request.birthDate());
        Integer reqYear = extractBirthYear(request.birthYear(), request.birthDate());

        if (reqFullDate != null && !candidate.birthDates().isEmpty()) {
            for (String candDate : candidate.birthDates()) {
                String normCandDate = extractFullDate(candDate);
                if (reqFullDate.equals(normCandDate)) {
                    adjustments.add(new ScoreAdjustment(
                            "DOB_EXACT_MATCH",
                            DELTA_DOB_EXACT_MATCH,
                            "Exact DOB match: " + reqFullDate
                    ));
                    return new DobMatchOutcome(DELTA_DOB_EXACT_MATCH, true);
                }
            }
        }

        if (reqYear != null && !candidate.birthYears().isEmpty()) {
            if (candidate.birthYears().contains(reqYear)) {
                adjustments.add(new ScoreAdjustment(
                        "DOB_YEAR_MATCH",
                        DELTA_DOB_YEAR_MATCH,
                        "Birth year match: " + reqYear
                ));
                return new DobMatchOutcome(DELTA_DOB_YEAR_MATCH, true);
            } else {
                adjustments.add(new ScoreAdjustment(
                        "DOB_YEAR_MISMATCH",
                        DELTA_DOB_YEAR_MISMATCH,
                        "Birth year mismatch: request=" + reqYear + " vs candidate=" + candidate.birthYears()
                ));
                return new DobMatchOutcome(DELTA_DOB_YEAR_MISMATCH, false);
            }
        }
        return new DobMatchOutcome(0.0, false);
    }

    private Optional<String> findHardUniqueIdMatch(List<String> requestIds, List<String> candidateIds) {
        if (requestIds == null || requestIds.isEmpty() || candidateIds == null || candidateIds.isEmpty()) {
            return Optional.empty();
        }
        Set<String> normalizedCandidateIds = new LinkedHashSet<>();
        for (String cid : candidateIds) {
            addNormalizedIdVariants(normalizedCandidateIds, cid);
        }
        if (normalizedCandidateIds.isEmpty()) {
            return Optional.empty();
        }
        for (String rid : requestIds) {
            Set<String> reqVariants = new LinkedHashSet<>();
            addNormalizedIdVariants(reqVariants, rid);
            for (String variant : reqVariants) {
                if (normalizedCandidateIds.contains(variant)) {
                    return Optional.of(variant);
                }
            }
        }
        return Optional.empty();
    }

    private static void addNormalizedIdVariants(Set<String> target, String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return;
        }
        String norm = NON_ALNUM_UPPER.matcher(
                LATIN_ASCII.transliterate(rawId).toUpperCase(Locale.ROOT)).replaceAll("");
        if (norm.length() >= MIN_UNIQUE_ID_LENGTH) {
            target.add(norm);
            if (norm.startsWith("IMO") && norm.length() == 10
                    && norm.substring(3).chars().allMatch(Character::isDigit)) {
                target.add(norm.substring(3));
            }
        }
    }

    private List<String> extractNormalizedQueryNames(ScreeningRequest request, boolean stripCorporate) {
        Set<String> names = new LinkedHashSet<>();
        if (request.partyName() != null && !request.partyName().isBlank()) {
            String n = normalizeNameForScoring(request.partyName(), stripCorporate);
            if (!n.isEmpty()) {
                names.add(n);
            }
        }
        if (request.companyName() != null && !request.companyName().isBlank()) {
            String n = normalizeNameForScoring(request.companyName(), true);
            if (!n.isEmpty()) {
                names.add(n);
            }
        }
        return List.copyOf(names);
    }

    public static String normalizeNameForScoring(String raw, boolean stripCorporate) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String latin = LATIN_ASCII.transliterate(raw);
        String nfkd = Normalizer.normalize(latin, Normalizer.Form.NFKD);
        String noMarks = COMBINING_MARKS.matcher(nfkd).replaceAll("").toLowerCase(Locale.ROOT);
        String cleaned = NON_ALNUM_SPACE.matcher(noMarks).replaceAll(" ");
        String collapsed = MULTI_SPACE.matcher(cleaned).replaceAll(" ").trim();
        if (!stripCorporate || collapsed.isEmpty()) {
            return collapsed;
        }
        String working = collapsed;
        for (Pattern p : CORPORATE_DESIGNATORS) {
            String stripped = MULTI_SPACE.matcher(p.matcher(working).replaceAll(" ")).replaceAll(" ").trim();
            if (stripped.length() >= 2) {
                working = stripped;
            }
        }
        return working;
    }

    private double levenshteinSimilarity(String a, String b) {
        if (a.equals(b)) {
            return 1.0;
        }
        int maxLen = Math.max(a.length(), b.length());
        if (maxLen == 0) {
            return 1.0;
        }
        int dist = levenshtein.apply(a, b);
        return Math.max(0.0, 1.0 - ((double) dist / maxLen));
    }

    private Set<String> extractPhoneticCodes(String normalized) {
        Set<String> codes = new LinkedHashSet<>();
        for (String token : tokenize(normalized)) {
            if (token.length() < 2) {
                continue;
            }
            String primary = doubleMetaphone.doubleMetaphone(token, false);
            if (primary != null && !primary.isEmpty()) {
                codes.add(primary);
            }
            String alternate = doubleMetaphone.doubleMetaphone(token, true);
            if (alternate != null && !alternate.isEmpty()) {
                codes.add(alternate);
            }
        }
        return codes;
    }

    private static Set<String> tokenize(String normalized) {
        if (normalized == null || normalized.isBlank()) {
            return Set.of();
        }
        return new LinkedHashSet<>(Arrays.stream(normalized.split("\\s+"))
                .filter(s -> !s.isBlank())
                .toList());
    }

    private static String joinTokens(TreeSet<String> first, TreeSet<String> second) {
        List<String> all = new ArrayList<>(first.size() + second.size());
        all.addAll(first);
        all.addAll(second);
        return String.join(" ", all);
    }

    private static EntitySchemaType inferRequestEntityType(ScreeningRequest request) {
        if (request.entityTypeHint() != null) {
            return request.entityTypeHint();
        }
        if (request.companyName() != null && !request.companyName().isBlank()
                && (request.partyName() == null || request.partyName().isBlank())) {
            return EntitySchemaType.COMPANY;
        }
        if (request.companyName() != null && !request.companyName().isBlank()) {
            return EntitySchemaType.COMPANY;
        }
        if (request.partyName() != null && !request.partyName().isBlank()) {
            return EntitySchemaType.PERSON;
        }
        return null;
    }

    private static String extractFullDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher m = FULL_DATE_PATTERN.matcher(raw.trim());
        return m.find() ? m.group(1) : null;
    }

    private static Integer extractBirthYear(Integer explicitYear, String rawBirthDate) {
        if (explicitYear != null) {
            return explicitYear;
        }
        if (rawBirthDate != null && !rawBirthDate.isBlank()) {
            Matcher m = YEAR_PATTERN.matcher(rawBirthDate.trim());
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        }
        return null;
    }

    private static void addCountryIso(Set<String> target, String raw) {
        if (raw != null && !raw.isBlank()) {
            String upper = raw.trim().toUpperCase(Locale.ROOT);
            if (upper.length() == 2) {
                target.add(upper);
            }
        }
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private record GeoMatchOutcome(double delta, boolean directCountryMatch) {}

    private record DobMatchOutcome(double delta, boolean birthYearMatch) {}

    private record WeakAliasMatch(double jaroWinkler, String matchedAlias) {}

    private record SemanticSignal(double score, NameMatchEvidence evidence) {}

    /** The resolved name score with the orthographic components of the alias that produced it. */
    private record NameScore(
            double compositeScore,
            double jaroWinkler,
            double tokenSetRatio,
            double phoneticDice,
            String matchedAlias,
            List<NameMatchEvidence> evidence
    ) {}

    public record NameMatchResult(
            double compositeScore,
            double jaroWinkler,
            double tokenSetRatio,
            double phoneticDice,
            String matchedAlias
    ) {
        static final NameMatchResult ZERO = new NameMatchResult(0.0, 0.0, 0.0, 0.0, null);
    }
}
