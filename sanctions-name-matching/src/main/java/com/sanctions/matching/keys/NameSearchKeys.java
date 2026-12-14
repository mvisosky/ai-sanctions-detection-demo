package com.sanctions.matching.keys;

import com.sanctions.matching.NameKind;
import com.sanctions.matching.analysis.AnalyzedName;
import com.sanctions.matching.analysis.NameAnalyzer;
import com.sanctions.matching.analysis.NameToken;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Derives the keyword keys that connect a screened name to listed names in Stage 1 recall.
 *
 * <p>The ETL calls {@link #forIndex} for each entity and stores the result in the {@code name_keys}
 * and {@code name_phonetic_keys} fields. The screening engine calls {@link #forQuery} and looks the
 * keys up with {@code terms} queries. Because both go through the same {@link NameAnalyzer}, a
 * nickname, spelling variant, business synonym or sound-alike on either side yields a shared key.
 *
 * <p>Key prefixes: {@code v:} spelling variant, {@code s:} word stem, {@code n:} lexicon class
 * (nickname, cognate, listed romanization), {@code c:} business concept, {@code k:} consonant
 * skeleton, {@code q:} whole name with word breaks removed. Titles, legal forms, particles and
 * initials never produce keys, so they cannot drive recall.
 */
public final class NameSearchKeys {

    private static final int MIN_KEY_LENGTH = 2;
    private static final int MIN_SQUASHED_LENGTH = 4;

    private final NameAnalyzer analyzer;

    public NameSearchKeys(NameAnalyzer analyzer) {
        this.analyzer = Objects.requireNonNull(analyzer, "analyzer must not be null");
    }

    /** Keys stored on an indexed entity. */
    public record IndexKeys(Set<String> nameKeys, Set<String> phoneticKeys) {
        public IndexKeys {
            nameKeys = nameKeys == null ? Set.of() : java.util.Collections.unmodifiableSet(new LinkedHashSet<>(nameKeys));
            phoneticKeys = phoneticKeys == null
                    ? Set.of()
                    : java.util.Collections.unmodifiableSet(new LinkedHashSet<>(phoneticKeys));
        }
    }

    /** Alternative keys for one word of a screened name. Matching any one of them matches the word. */
    public record TokenKeys(String token, Set<String> nameKeys, Set<String> phoneticKeys) {
        public TokenKeys {
            nameKeys = nameKeys == null ? Set.of() : java.util.Collections.unmodifiableSet(new LinkedHashSet<>(nameKeys));
            phoneticKeys = phoneticKeys == null
                    ? Set.of()
                    : java.util.Collections.unmodifiableSet(new LinkedHashSet<>(phoneticKeys));
        }
    }

    /**
     * Keys for one reading of a screened name.
     *
     * @param tokens       per-word alternatives, in name order
     * @param squashedKey  {@code q:} key for the whole name, or {@code null} when too short
     */
    public record QueryKeys(List<TokenKeys> tokens, String squashedKey) {
        public QueryKeys {
            tokens = tokens == null ? List.of() : List.copyOf(tokens);
        }
    }

    /**
     * Keys for every strong name of an entity.
     *
     * @param rawStrongNames names as they appear on the list (any script); must not include weak aliases
     */
    public IndexKeys forIndex(Collection<String> rawStrongNames, NameKind kind) {
        Set<String> nameKeys = new LinkedHashSet<>();
        Set<String> phoneticKeys = new LinkedHashSet<>();
        if (rawStrongNames == null) {
            return new IndexKeys(nameKeys, phoneticKeys);
        }
        for (String raw : rawStrongNames) {
            for (AnalyzedName analyzed : analyzer.analyzeAll(raw, kind)) {
                for (NameToken token : analyzed.searchableTokens()) {
                    addNameKeys(nameKeys, token, kind, true);
                    phoneticKeys.addAll(token.phoneticKeys());
                }
                String squashed = analyzed.squashedKey();
                if (squashed.length() >= MIN_SQUASHED_LENGTH) {
                    nameKeys.add("q:" + squashed);
                }
            }
        }
        return new IndexKeys(nameKeys, phoneticKeys);
    }

    /** Keys for each romanization of a screened name, read as {@code kind}. */
    public List<QueryKeys> forQuery(String rawName, NameKind kind) {
        List<QueryKeys> readings = new ArrayList<>();
        for (AnalyzedName analyzed : analyzer.analyzeAll(rawName, kind)) {
            List<TokenKeys> tokens = new ArrayList<>();
            for (NameToken token : analyzed.searchableTokens()) {
                Set<String> nameKeys = new LinkedHashSet<>();
                addNameKeys(nameKeys, token, kind, false);
                if (!nameKeys.isEmpty() || !token.phoneticKeys().isEmpty()) {
                    tokens.add(new TokenKeys(token.text(), nameKeys, token.phoneticKeys()));
                }
            }
            if (tokens.isEmpty()) {
                continue;
            }
            String squashed = analyzed.squashedKey();
            readings.add(new QueryKeys(tokens, squashed.length() >= MIN_SQUASHED_LENGTH ? "q:" + squashed : null));
        }
        return readings;
    }

    private static void addNameKeys(Set<String> out, NameToken token, NameKind kind, boolean indexSide) {
        for (String variantKey : token.variantKeys()) {
            if (variantKey.length() >= MIN_KEY_LENGTH) {
                out.add("v:" + variantKey);
            }
        }
        // Emitted even when the stem equals the word, so "eagle" on one side meets "eagles" on the other.
        if (kind != NameKind.PERSON && token.stem() != null && token.stem().length() >= MIN_KEY_LENGTH) {
            out.add("s:" + token.stem());
        }
        for (String className : token.variantClasses().keySet()) {
            out.add("n:" + className);
        }
        for (String concept : token.concepts()) {
            out.add("c:" + concept);
        }
        // The index only carries skeleton keys for words that look unvowelled; a query offers the
        // skeleton of every word so a vowelled spelling can find them.
        if (token.skeleton().length() >= 3 && (!indexSide || token.skeletonEligible())) {
            out.add("k:" + token.skeleton());
        }
    }
}
