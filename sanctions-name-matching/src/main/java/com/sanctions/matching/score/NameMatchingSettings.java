package com.sanctions.matching.score;

/**
 * Tunable parts of name matching. Every channel can be switched off, for example to compare alert
 * volume with and without it.
 *
 * @param transliterationEnabled  spelling-variant keys, stems and lexicon romanization classes
 * @param nicknameEnabled         nickname and cognate classes (persons)
 * @param semanticEnabled         business-concept equivalence and embedding similarity (organisations)
 * @param phoneticEnabled         phonetic keys and consonant-skeleton comparison
 * @param fuzzyEnabled            token-level Jaro-Winkler
 * @param softOnlyCap             ceiling for a name score in which no distinctive token is anchored by
 *                                an exact, spelling-variant or strong fuzzy match; kept below the
 *                                default alert threshold so such a match needs corroboration
 * @param embeddingCosineFloor    cosine similarity at which an embedding match starts to count
 * @param embeddingCosineFull     cosine similarity at which an embedding match reaches its cap
 * @param embeddingAnchoredCap    ceiling for an embedding match that also has an anchored token
 */
public record NameMatchingSettings(
        boolean transliterationEnabled,
        boolean nicknameEnabled,
        boolean semanticEnabled,
        boolean phoneticEnabled,
        boolean fuzzyEnabled,
        double softOnlyCap,
        double embeddingCosineFloor,
        double embeddingCosineFull,
        double embeddingAnchoredCap
) {
    public static final double DEFAULT_SOFT_ONLY_CAP = 0.84;
    public static final double DEFAULT_EMBEDDING_COSINE_FLOOR = 0.80;
    public static final double DEFAULT_EMBEDDING_COSINE_FULL = 0.92;
    public static final double DEFAULT_EMBEDDING_ANCHORED_CAP = 0.90;

    public static NameMatchingSettings defaults() {
        return new NameMatchingSettings(
                true, true, true, true, true,
                DEFAULT_SOFT_ONLY_CAP,
                DEFAULT_EMBEDDING_COSINE_FLOOR,
                DEFAULT_EMBEDDING_COSINE_FULL,
                DEFAULT_EMBEDDING_ANCHORED_CAP);
    }

    /** Settings with every new channel off: name scoring falls back to exact token alignment. */
    public static NameMatchingSettings allChannelsDisabled() {
        return new NameMatchingSettings(
                false, false, false, false, false,
                DEFAULT_SOFT_ONLY_CAP,
                DEFAULT_EMBEDDING_COSINE_FLOOR,
                DEFAULT_EMBEDDING_COSINE_FULL,
                DEFAULT_EMBEDDING_ANCHORED_CAP);
    }
}
