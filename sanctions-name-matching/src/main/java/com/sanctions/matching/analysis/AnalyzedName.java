package com.sanctions.matching.analysis;

import com.sanctions.matching.NameKind;
import java.util.List;

/**
 * A name after romanization, tokenization and role assignment.
 *
 * @param source    the romanized spelling this analysis was made from
 * @param kind      how the name was read (person, organisation, other)
 * @param tokens    every token, including ignored titles and legal forms
 */
public record AnalyzedName(String source, NameKind kind, List<NameToken> tokens) {

    public AnalyzedName {
        tokens = tokens == null ? List.of() : List.copyOf(tokens);
    }

    /** Tokens that count towards a match, in name order. */
    public List<NameToken> weightedTokens() {
        return tokens.stream().filter(t -> t.weight() > 0.0).toList();
    }

    /** Tokens that may drive Stage 1 recall. */
    public List<NameToken> searchableTokens() {
        return tokens.stream().filter(t -> t.role().isSearchable()).toList();
    }

    public boolean isEmpty() {
        return weightedTokens().isEmpty();
    }

    /**
     * The searchable tokens' primary spelling keys joined without spaces. Equal for names that differ
     * only in where the words are broken ({@code jin ping} / {@code jinping}).
     */
    public String squashedKey() {
        StringBuilder sb = new StringBuilder();
        for (NameToken token : tokens) {
            if (token.role().isSearchable()) {
                sb.append(token.primaryVariantKey());
            }
        }
        return sb.toString();
    }
}
