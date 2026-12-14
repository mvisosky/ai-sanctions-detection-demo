package com.sanctions.matching.score;

import com.sanctions.domain.screening.NameMatchChannel;
import com.sanctions.domain.screening.NameMatchEvidence;
import com.sanctions.matching.NameKind;
import com.sanctions.matching.analysis.AnalyzedName;
import com.sanctions.matching.analysis.NameToken;
import com.sanctions.matching.analysis.TokenRole;
import com.sanctions.matching.lexicon.NameLexicon.VariantType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.apache.commons.text.similarity.LevenshteinDistance;

/**
 * Scores two analysed names by aligning their tokens one to one.
 *
 * <p>Each token pair gets the similarity of its strongest applicable channel. Pairs are then chosen
 * greedily from the most similar down, and the name score is the weight-averaged similarity of the
 * chosen pairs over the weight of all tokens on both sides, so unmatched distinctive words pull the
 * score down while unmatched titles, legal forms and particles barely matter.
 *
 * <p>The scorer is deterministic and stateless.
 */
public final class TokenAlignmentScorer {

    public static final double SIM_EXACT = 1.00;
    public static final double SIM_TRANSLITERATION = 0.96;
    public static final double SIM_NICKNAME = 0.92;
    public static final double SIM_SEMANTIC = 0.90;
    public static final double SIM_PHONETIC = 0.88;
    public static final double SIM_SKELETON = 0.88;
    public static final double SIM_COGNATE = 0.86;
    public static final double SIM_INITIAL = 0.70;

    /** Jaro-Winkler below this is not treated as a fuzzy match at all. */
    public static final double FUZZY_FLOOR = 0.88;
    /** Jaro-Winkler at or above this is strong enough to anchor a match. */
    public static final double FUZZY_ANCHOR_FLOOR = 0.92;
    /** A fuzzy match never outranks a recognised spelling variant. */
    public static final double FUZZY_CEILING = 0.95;
    /** Similarity given to names that are the same letters broken into words differently. */
    public static final double SIM_SQUASHED = 0.97;

    private static final int MIN_FUZZY_LENGTH = 4;
    private static final int SHORT_WORD_LENGTH = 5;
    private static final int MIN_SKELETON_LENGTH = 3;
    private static final int MIN_SQUASHED_LENGTH = 4;
    private static final double PAIR_ACCEPT_FLOOR = 0.70;

    private static final Comparator<Pair> STRONGEST_FIRST = Comparator
            .comparingDouble((Pair p) -> -p.similarity())
            .thenComparingDouble(p -> -p.weight())
            .thenComparingInt(Pair::queryIndex)
            .thenComparingInt(Pair::listedIndex);

    private final NameMatchingSettings settings;
    private final JaroWinklerSimilarity jaroWinkler = new JaroWinklerSimilarity();

    public TokenAlignmentScorer(NameMatchingSettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
    }

    public AlignmentResult align(AnalyzedName query, AnalyzedName listed) {
        List<NameToken> q = query.weightedTokens();
        List<NameToken> a = listed.weightedTokens();
        if (q.isEmpty() || a.isEmpty()) {
            return AlignmentResult.NONE;
        }
        NameKind kind = query.kind() == listed.kind() ? query.kind() : NameKind.OTHER;

        List<Pair> chosen = chooseOneToOne(candidatePairs(q, a, kind), q.size(), a.size());

        double matched = 0.0;
        double total = unmatchedWeight(q, a, chosen);
        boolean anchored = false;
        List<NameMatchEvidence> evidence = new ArrayList<>(chosen.size() + 1);
        for (Pair pair : chosen) {
            matched += pair.weight() * pair.similarity();
            total += pair.weight();
            anchored |= pair.anchoring();
            evidence.add(new NameMatchEvidence(
                    q.get(pair.queryIndex()).text(),
                    a.get(pair.listedIndex()).text(),
                    pair.channel(),
                    round3(pair.similarity()),
                    pair.detail()));
        }
        double score = total == 0.0 ? 0.0 : matched / total;

        if (score < SIM_SQUASHED && sameLettersDifferentWordBreaks(query, listed)) {
            score = SIM_SQUASHED;
            anchored = true;
            evidence.addFirst(new NameMatchEvidence(
                    query.source(),
                    listed.source(),
                    NameMatchChannel.TRANSLITERATION,
                    SIM_SQUASHED,
                    "same letters with different word breaks or spelling"));
        }

        if (!anchored) {
            score = Math.min(score, settings.softOnlyCap());
        }
        return new AlignmentResult(round6(score), anchored, evidence);
    }

    // ------------------------------------------------------------------------------- alignment

    private List<Pair> candidatePairs(List<NameToken> q, List<NameToken> a, NameKind kind) {
        List<Pair> candidates = new ArrayList<>();
        for (int i = 0; i < q.size(); i++) {
            for (int j = 0; j < a.size(); j++) {
                Pair pair = compare(new PairContext(q.get(i), a.get(j), i, j, kind));
                if (pair != null && pair.similarity() >= PAIR_ACCEPT_FLOOR) {
                    candidates.add(pair);
                }
            }
        }
        candidates.sort(STRONGEST_FIRST);
        return candidates;
    }

    /** Takes pairs from strongest to weakest, using each token at most once. */
    private static List<Pair> chooseOneToOne(List<Pair> strongestFirst, int querySize, int listedSize) {
        boolean[] usedQuery = new boolean[querySize];
        boolean[] usedListed = new boolean[listedSize];
        List<Pair> chosen = new ArrayList<>();
        for (Pair pair : strongestFirst) {
            if (!usedQuery[pair.queryIndex()] && !usedListed[pair.listedIndex()]) {
                usedQuery[pair.queryIndex()] = true;
                usedListed[pair.listedIndex()] = true;
                chosen.add(pair);
            }
        }
        return chosen;
    }

    private static double unmatchedWeight(List<NameToken> q, List<NameToken> a, List<Pair> chosen) {
        boolean[] usedQuery = new boolean[q.size()];
        boolean[] usedListed = new boolean[a.size()];
        for (Pair pair : chosen) {
            usedQuery[pair.queryIndex()] = true;
            usedListed[pair.listedIndex()] = true;
        }
        double weight = 0.0;
        for (int i = 0; i < q.size(); i++) {
            if (!usedQuery[i]) {
                weight += q.get(i).weight();
            }
        }
        for (int j = 0; j < a.size(); j++) {
            if (!usedListed[j]) {
                weight += a.get(j).weight();
            }
        }
        return weight;
    }

    /** "jin ping" / "jinping", "abdul rasheed" / "abdulrasheed". */
    private boolean sameLettersDifferentWordBreaks(AnalyzedName query, AnalyzedName listed) {
        if (!settings.transliterationEnabled()) {
            return false;
        }
        String squashed = query.squashedKey();
        return squashed.length() >= MIN_SQUASHED_LENGTH && squashed.equals(listed.squashedKey());
    }

    // --------------------------------------------------------------------------- pair channels

    /** Best similarity between two tokens, or {@code null} when no channel applies. */
    private Pair compare(PairContext ctx) {
        if (ctx.q().text().equals(ctx.a().text())) {
            return ctx.pair(SIM_EXACT, NameMatchChannel.EXACT, ctx.distinctive(), null);
        }
        // Low-information words only ever match themselves, apart from an initial and its full word.
        if (ctx.involves(TokenRole.PARTICLE)) {
            return null;
        }
        if (ctx.involves(TokenRole.INITIAL)) {
            return initialMatch(ctx);
        }
        Pair best = spellingVariant(ctx);
        best = better(best, lexiconClass(ctx));
        best = better(best, businessConcept(ctx));
        best = better(best, soundAlike(ctx));
        best = better(best, fuzzy(ctx));
        return best;
    }

    private static Pair initialMatch(PairContext ctx) {
        boolean bothInitials = ctx.q().role() == TokenRole.INITIAL && ctx.a().role() == TokenRole.INITIAL;
        if (bothInitials || ctx.kind() != NameKind.PERSON || ctx.q().text().charAt(0) != ctx.a().text().charAt(0)) {
            return null;
        }
        return ctx.pair(SIM_INITIAL, NameMatchChannel.INITIAL, false, "initial");
    }

    private Pair spellingVariant(PairContext ctx) {
        if (!settings.transliterationEnabled()) {
            return null;
        }
        if (intersects(ctx.q().variantKeys(), ctx.a().variantKeys())) {
            return ctx.pair(SIM_TRANSLITERATION, NameMatchChannel.TRANSLITERATION, ctx.distinctive(),
                    "spelling variant");
        }
        if (ctx.kind() != NameKind.PERSON && ctx.q().stem().equals(ctx.a().stem())) {
            return ctx.pair(SIM_TRANSLITERATION, NameMatchChannel.TRANSLITERATION, ctx.distinctive(),
                    "same word stem");
        }
        return null;
    }

    /** Listed romanizations apply to every kind of name; nicknames and cognates only to people. */
    private Pair lexiconClass(PairContext ctx) {
        ClassRelation relation = sharedClass(ctx.q().variantClasses(), ctx.a().variantClasses());
        if (relation == null) {
            return null;
        }
        boolean sameName = relation.closeness() == VariantType.TRANSLIT || relation.closeness() == VariantType.CANONICAL;
        if (sameName) {
            return settings.transliterationEnabled()
                    ? ctx.pair(SIM_TRANSLITERATION, NameMatchChannel.TRANSLITERATION, ctx.distinctive(),
                            "listed spelling of " + relation.className())
                    : null;
        }
        if (ctx.kind() != NameKind.PERSON || !settings.nicknameEnabled()) {
            return null;
        }
        boolean cognate = relation.closeness() == VariantType.COGNATE;
        return ctx.pair(cognate ? SIM_COGNATE : SIM_NICKNAME, NameMatchChannel.NICKNAME, false,
                (cognate ? "cognate of " : "nickname of ") + relation.className());
    }

    private Pair businessConcept(PairContext ctx) {
        if (ctx.kind() != NameKind.ORGANIZATION || !settings.semanticEnabled()) {
            return null;
        }
        String concept = firstShared(ctx.q().concepts(), ctx.a().concepts());
        return concept == null
                ? null
                : ctx.pair(SIM_SEMANTIC, NameMatchChannel.SEMANTIC, false, "business concept " + concept);
    }

    private Pair soundAlike(PairContext ctx) {
        if (!settings.phoneticEnabled()) {
            return null;
        }
        String phoneticKey = firstShared(ctx.q().phoneticKeys(), ctx.a().phoneticKeys());
        if (phoneticKey != null) {
            return ctx.pair(SIM_PHONETIC, NameMatchChannel.PHONETIC, false, "sounds alike (" + phoneticKey + ")");
        }
        boolean unvowelledSide = ctx.q().skeletonEligible() || ctx.a().skeletonEligible();
        if (unvowelledSide && ctx.q().skeleton().length() >= MIN_SKELETON_LENGTH
                && ctx.q().skeleton().equals(ctx.a().skeleton())) {
            return ctx.pair(SIM_SKELETON, NameMatchChannel.TRANSLITERATION, false,
                    "same consonants as an unvowelled spelling");
        }
        return null;
    }

    private Pair fuzzy(PairContext ctx) {
        String left = ctx.q().text();
        String right = ctx.a().text();
        if (!settings.fuzzyEnabled() || left.length() < MIN_FUZZY_LENGTH || right.length() < MIN_FUZZY_LENGTH) {
            return null;
        }
        double jw = jaroWinkler.apply(left, right);
        if (jw < FUZZY_FLOOR || !withinEditBudget(left, right)) {
            return null;
        }
        return ctx.pair(Math.min(jw, FUZZY_CEILING), NameMatchChannel.FUZZY,
                ctx.distinctive() && jw >= FUZZY_ANCHOR_FLOOR,
                String.format(Locale.ROOT, "Jaro-Winkler %.3f", jw));
    }

    /**
     * Jaro-Winkler rewards a shared prefix so strongly that short, different names score high
     * ({@code jesus} / {@code jesse} is 0.907). A fuzzy match must also be within one edit for words
     * of up to five letters and two edits for longer ones.
     */
    private static boolean withinEditBudget(String left, String right) {
        int budget = Math.max(left.length(), right.length()) <= SHORT_WORD_LENGTH ? 1 : 2;
        Integer distance = new LevenshteinDistance(budget).apply(left, right);
        return distance != null && distance >= 0;
    }

    /** Keeps the more similar pair; on a tie keeps the earlier channel unless only the later anchors. */
    private static Pair better(Pair current, Pair candidate) {
        if (candidate == null) {
            return current;
        }
        if (current == null || candidate.similarity() > current.similarity()) {
            return candidate;
        }
        boolean tieBrokenByAnchor = candidate.similarity() == current.similarity()
                && candidate.anchoring() && !current.anchoring();
        return tieBrokenByAnchor ? candidate : current;
    }

    // ------------------------------------------------------------------------------- utilities

    private static boolean intersects(Set<String> left, Set<String> right) {
        if (left.isEmpty() || right.isEmpty()) {
            return false;
        }
        Set<String> small = left.size() <= right.size() ? left : right;
        Set<String> large = small == left ? right : left;
        for (String value : small) {
            if (large.contains(value)) {
                return true;
            }
        }
        return false;
    }

    /** Smallest shared element, so the reported key is the same on every run. */
    private static String firstShared(Set<String> left, Set<String> right) {
        String best = null;
        for (String value : left) {
            if (right.contains(value) && (best == null || value.compareTo(best) < 0)) {
                best = value;
            }
        }
        return best;
    }

    /**
     * The closest relation through a shared lexicon class. The relation of a pair is the weaker of the
     * two tokens' relations to the class: two romanizations give TRANSLIT, a nickname and the canonical
     * name give NICKNAME, anything involving a cognate gives COGNATE.
     */
    private static ClassRelation sharedClass(Map<String, VariantType> left, Map<String, VariantType> right) {
        ClassRelation best = null;
        for (Map.Entry<String, VariantType> entry : left.entrySet()) {
            VariantType other = right.get(entry.getKey());
            if (other == null) {
                continue;
            }
            VariantType weaker = entry.getValue().ordinal() >= other.ordinal() ? entry.getValue() : other;
            ClassRelation candidate = new ClassRelation(entry.getKey(), weaker);
            if (best == null || candidate.isCloserThan(best)) {
                best = candidate;
            }
        }
        return best;
    }

    private static double round3(double value) {
        return Math.round(value * 1_000.0) / 1_000.0;
    }

    private static double round6(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }

    private record ClassRelation(String className, VariantType closeness) {
        boolean isCloserThan(ClassRelation other) {
            if (closeness != other.closeness) {
                return closeness.ordinal() < other.closeness.ordinal();
            }
            return className.compareTo(other.className) < 0;
        }
    }

    /** One screened token against one listed token. */
    private record PairContext(NameToken q, NameToken a, int queryIndex, int listedIndex, NameKind kind) {

        /** A pair counts with the weight of its heavier token. */
        double weight() {
            return Math.max(q.weight(), a.weight());
        }

        /** Whether either token is a distinctive word of its name; only such pairs can anchor. */
        boolean distinctive() {
            return q.role() == TokenRole.CORE || a.role() == TokenRole.CORE;
        }

        boolean involves(TokenRole role) {
            return q.role() == role || a.role() == role;
        }

        Pair pair(double similarity, NameMatchChannel channel, boolean anchoring, String detail) {
            return new Pair(queryIndex, listedIndex, similarity, weight(), channel, anchoring, detail);
        }
    }

    private record Pair(
            int queryIndex,
            int listedIndex,
            double similarity,
            double weight,
            NameMatchChannel channel,
            boolean anchoring,
            String detail
    ) {}
}
