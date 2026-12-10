package com.sanctions.connector.b2b;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.connector.b2b.FiftyPercentOwnershipEvaluator.OwnershipEdge;
import com.sanctions.connector.b2b.FiftyPercentOwnershipEvaluator.OwnershipEvaluation;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FiftyPercentOwnershipEvaluatorTest {

    private final FiftyPercentOwnershipEvaluator evaluator = new FiftyPercentOwnershipEvaluator();

    @Test
    void blocksWhenAggregateOwnershipOfMultipleSanctionedOwnersReaches55Percent() {
        List<OwnershipEdge> edges = List.of(
                new OwnershipEdge("SDN-1", "TARGET-CO", 30.0),
                new OwnershipEdge("SDN-2", "TARGET-CO", 25.0),
                new OwnershipEdge("CLEAN-INVESTOR", "TARGET-CO", 45.0)
        );

        OwnershipEvaluation result = evaluator.evaluate("TARGET-CO", edges, Set.of("SDN-1", "SDN-2"));

        assertThat(result.blockedByFiftyPercentRule()).isTrue();
        assertThat(result.totalSanctionedOwnershipPct()).isEqualTo(55.0);
        assertThat(result.directSanctionedOwnershipPct()).isEqualTo(55.0);
        assertThat(result.cycleDetected()).isFalse();
        assertThat(result.contributingPaths()).hasSize(2);
    }

    @Test
    void doesNotBlockWhenAggregateSanctionedOwnershipIsBelow50Percent() {
        List<OwnershipEdge> edges = List.of(
                new OwnershipEdge("SDN-1", "TARGET-CO", 24.0),
                new OwnershipEdge("SDN-2", "TARGET-CO", 25.0)
        );

        OwnershipEvaluation result = evaluator.evaluate("TARGET-CO", edges, Set.of("SDN-1", "SDN-2"));

        assertThat(result.blockedByFiftyPercentRule()).isFalse();
        assertThat(result.totalSanctionedOwnershipPct()).isEqualTo(49.0);
    }

    @Test
    void blocksViaIndirectCascadeThroughBlockedHoldingCompany() {
        // SDN-1 owns 60% of HOLDCO -> HOLDCO is blocked by OFAC 50% rule -> HOLDCO owns 55% of SUBCO -> SUBCO blocked
        List<OwnershipEdge> edges = List.of(
                new OwnershipEdge("SDN-1", "HOLDCO", 60.0),
                new OwnershipEdge("HOLDCO", "SUBCO", 55.0)
        );

        OwnershipEvaluation result = evaluator.evaluate("SUBCO", edges, Set.of("SDN-1"));

        assertThat(result.blockedByFiftyPercentRule()).isTrue();
        assertThat(result.totalSanctionedOwnershipPct()).isEqualTo(55.0);
        assertThat(result.indirectSanctionedOwnershipPct()).isEqualTo(33.0);
    }

    @Test
    void handlesOwnershipCyclesSafelyWithoutInfiniteRecursion() {
        List<OwnershipEdge> edges = List.of(
                new OwnershipEdge("SHELL-A", "SHELL-B", 40.0),
                new OwnershipEdge("SHELL-B", "SHELL-A", 40.0),
                new OwnershipEdge("SDN-1", "SHELL-A", 30.0),
                new OwnershipEdge("SDN-2", "SHELL-B", 25.0)
        );

        OwnershipEvaluation result = evaluator.evaluate("SHELL-B", edges, Set.of("SDN-1", "SDN-2"));

        assertThat(result.cycleDetected()).isTrue();
        assertThat(result.blockedByFiftyPercentRule()).isFalse();
        assertThat(result.totalSanctionedOwnershipPct()).isEqualTo(37.0); // 25% direct + 40%*30%=12% indirect
    }
}
