package com.sanctions.matching;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.matching.score.AlignmentResult;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

/** Pairs that the fuzzy channels must not turn into matches. */
class NegativeControlPairsTest {

    private static final NameMatcher MATCHER = new NameMatcher();

    @ParameterizedTest(name = "[{0}] {1} !~ {2}")
    @CsvFileSource(resources = "/negative-pairs.csv", delimiter = '|', encoding = "UTF-8")
    void pairStaysBelowItsCeilingInBothDirections(String kind, String screened, String listed, double maxScore) {
        NameKind nameKind = NameKind.valueOf(kind);

        AlignmentResult forward = MATCHER.score(screened, listed, nameKind);
        AlignmentResult backward = MATCHER.score(listed, screened, nameKind);

        assertThat(forward.score())
                .as("aligned score of '%s' against '%s' (evidence %s)", screened, listed, forward.evidence())
                .isLessThanOrEqualTo(maxScore);
        assertThat(backward.score())
                .as("aligned score of '%s' against '%s' (evidence %s)", listed, screened, backward.evidence())
                .isLessThanOrEqualTo(maxScore);
    }
}
