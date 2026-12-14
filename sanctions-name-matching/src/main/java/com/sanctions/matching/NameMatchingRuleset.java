package com.sanctions.matching;

/**
 * Version of the name-matching rules and dictionaries.
 *
 * <p>Index-side keys (written by the ETL) and query-side keys (computed by the screening engine)
 * only line up when both were produced by the same ruleset. The version is stored on every indexed
 * document and in every screening result, so an auditor can tell which rules produced a score.
 * Bump it whenever folding rules, phonetic encoders or lexicon files change.
 */
public final class NameMatchingRuleset {

    public static final String VERSION = "nm-2026.12.1";

    private NameMatchingRuleset() {
    }
}
