package com.sanctions.matching;

import com.sanctions.domain.screening.NameMatchEvidence;
import com.sanctions.matching.analysis.AnalyzedName;
import com.sanctions.matching.analysis.NameAnalyzer;
import com.sanctions.matching.score.AlignmentResult;
import com.sanctions.matching.score.NameMatchingSettings;
import com.sanctions.matching.score.TokenAlignmentScorer;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Entry point for comparing a screened name with listed names. Combines {@link NameAnalyzer} and
 * {@link TokenAlignmentScorer}; thread-safe and safe to share.
 */
public final class NameMatcher {

    private final NameAnalyzer analyzer;
    private final TokenAlignmentScorer scorer;
    private final NameMatchingSettings settings;

    public NameMatcher() {
        this(NameMatchingSettings.defaults());
    }

    public NameMatcher(NameMatchingSettings settings) {
        this(new NameAnalyzer(), settings);
    }

    public NameMatcher(NameAnalyzer analyzer, NameMatchingSettings settings) {
        this.analyzer = Objects.requireNonNull(analyzer, "analyzer must not be null");
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.scorer = new TokenAlignmentScorer(settings);
    }

    public NameAnalyzer analyzer() {
        return analyzer;
    }

    public NameMatchingSettings settings() {
        return settings;
    }

    /** Best alignment between any romanization of {@code rawQuery} and any of {@code rawListed}. */
    public AlignmentResult score(String rawQuery, String rawListed, NameKind kind) {
        AlignmentResult best = AlignmentResult.NONE;
        List<AnalyzedName> queryForms = analyzer.analyzeAll(rawQuery, kind);
        if (queryForms.isEmpty()) {
            return best;
        }
        for (AnalyzedName listed : analyzer.analyzeAll(rawListed, kind)) {
            for (AnalyzedName query : queryForms) {
                AlignmentResult current = scorer.align(query, listed);
                if (current.score() > best.score()) {
                    best = current;
                }
            }
        }
        return best;
    }

    /**
     * Best alignment of any screened name against any listed name. Ties keep the earlier listed
     * name, so the result does not depend on iteration order beyond the order given.
     */
    public BestMatch bestMatch(Collection<String> rawQueries, Collection<String> rawListedNames, NameKind kind) {
        BestMatch best = BestMatch.NONE;
        if (rawQueries == null || rawListedNames == null) {
            return best;
        }
        for (String rawQuery : rawQueries) {
            List<AnalyzedName> queryForms = analyzer.analyzeAll(rawQuery, kind);
            if (queryForms.isEmpty()) {
                continue;
            }
            for (String rawListed : rawListedNames) {
                for (AnalyzedName listed : analyzer.analyzeAll(rawListed, kind)) {
                    for (AnalyzedName query : queryForms) {
                        AlignmentResult current = scorer.align(query, listed);
                        if (current.score() > best.score()) {
                            best = new BestMatch(current.score(), current.anchored(), rawQuery, rawListed,
                                    current.evidence());
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * @param score        aligned similarity in {@code [0, 1]}
     * @param anchored     whether a distinctive token is anchored (see {@link AlignmentResult})
     * @param queryName    the screened name that produced the best score
     * @param listedName   the listed name that produced the best score
     * @param evidence     matched token pairs
     */
    public record BestMatch(
            double score,
            boolean anchored,
            String queryName,
            String listedName,
            List<NameMatchEvidence> evidence
    ) {
        public static final BestMatch NONE = new BestMatch(0.0, false, null, null, List.of());

        public BestMatch {
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }
    }
}
