package com.sanctions.domain.screening;

/**
 * The reason two name tokens (or two whole names) were considered equivalent by Stage 2 scoring.
 * Ordered from strongest to weakest evidence.
 */
public enum NameMatchChannel {
    /** Identical after case, diacritic and punctuation normalization. */
    EXACT,
    /** Same name written under a different romanization or spelling convention, or the same word stem. */
    TRANSLITERATION,
    /** Hypocorism or cross-language cognate of the same given name (William / Bill / Guillermo). */
    NICKNAME,
    /** Same business concept (pharma / drugs) or embedding-based similarity of organisation names. */
    SEMANTIC,
    /** Sounds alike under at least one phonetic encoder (Jesus / Heyzeus). */
    PHONETIC,
    /** Close by edit distance (Jaro-Winkler) without a more specific explanation. */
    FUZZY,
    /** A single-letter initial matching the first letter of a full token. */
    INITIAL
}
