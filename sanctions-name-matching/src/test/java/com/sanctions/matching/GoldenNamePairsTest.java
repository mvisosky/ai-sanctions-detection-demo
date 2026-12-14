package com.sanctions.matching;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.domain.screening.NameMatchChannel;
import com.sanctions.domain.screening.NameMatchEvidence;
import com.sanctions.matching.keys.NameSearchKeys;
import com.sanctions.matching.keys.NameSearchKeys.IndexKeys;
import com.sanctions.matching.keys.NameSearchKeys.QueryKeys;
import com.sanctions.matching.keys.NameSearchKeys.TokenKeys;
import com.sanctions.matching.score.AlignmentResult;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

/**
 * Acceptance pairs for the five requested capabilities: phonetic similarity, transliteration and
 * spelling variants, semantic similarity, nicknames and honorifics, and multiple languages.
 * Each pair must score in Stage 2 and be reachable through Stage 1 keys.
 */
class GoldenNamePairsTest {

    private static final NameMatcher MATCHER = new NameMatcher();
    private static final NameSearchKeys KEYS = new NameSearchKeys(MATCHER.analyzer());

    @ParameterizedTest(name = "[{0}] {1} ~ {2}")
    @CsvFileSource(resources = "/golden-pairs.csv", delimiter = '|', encoding = "UTF-8")
    void pairScoresAboveItsFloorInBothDirections(
            String kind, String screened, String listed, String channel, double minScore) {
        NameKind nameKind = NameKind.valueOf(kind);

        AlignmentResult forward = MATCHER.score(screened, listed, nameKind);
        AlignmentResult backward = MATCHER.score(listed, screened, nameKind);

        assertThat(forward.score())
                .as("aligned score of '%s' against '%s' (evidence %s)", screened, listed, forward.evidence())
                .isGreaterThanOrEqualTo(minScore);
        assertThat(backward.score())
                .as("aligned score of '%s' against '%s' (evidence %s)", listed, screened, backward.evidence())
                .isGreaterThanOrEqualTo(minScore);

        if (channel != null && !channel.isBlank()) {
            assertThat(forward.evidence())
                    .as("evidence for '%s' against '%s'", screened, listed)
                    .extracting(NameMatchEvidence::channel)
                    .contains(NameMatchChannel.valueOf(channel.trim()));
        }
    }

    @ParameterizedTest(name = "[{0}] {1} recalls {2}")
    @CsvFileSource(resources = "/golden-pairs.csv", delimiter = '|', encoding = "UTF-8")
    void pairIsReachableThroughStageOneKeys(
            String kind, String screened, String listed, String channel, double minScore) {
        NameKind nameKind = NameKind.valueOf(kind);
        IndexKeys indexKeys = KEYS.forIndex(List.of(listed), nameKind);

        boolean reachable = false;
        for (QueryKeys reading : KEYS.forQuery(screened, nameKind)) {
            if (reading.squashedKey() != null && indexKeys.nameKeys().contains(reading.squashedKey())) {
                reachable = true;
                break;
            }
            int tokens = reading.tokens().size();
            int required = Math.max(1, (int) Math.floor(tokens * 0.75));
            int nameHits = 0;
            int phoneticHits = 0;
            for (TokenKeys token : reading.tokens()) {
                if (!Collections.disjoint(token.nameKeys(), indexKeys.nameKeys())) {
                    nameHits++;
                }
                if (!Collections.disjoint(token.phoneticKeys(), indexKeys.phoneticKeys())) {
                    phoneticHits++;
                }
            }
            if (nameHits >= required || phoneticHits >= required) {
                reachable = true;
                break;
            }
        }
        assertThat(reachable)
                .as("'%s' must share enough Stage 1 keys with '%s' (query %s, index %s)",
                        screened, listed, KEYS.forQuery(screened, nameKind), indexKeys)
                .isTrue();
    }
}
