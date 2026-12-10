package com.sanctions.connector.b2b;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Evaluates the OFAC 50 Percent Rule over corporate ownership graphs using cycle-safe
 * graph traversal. Aggregates direct and indirect ownership held by sanctioned owners
 * (single >= 50% OR aggregate >= 50%, including recursive OFAC cascade through >= 50%
 * blocked intermediate holding companies).
 */
public class FiftyPercentOwnershipEvaluator {

    public static final double OFAC_BLOCKING_THRESHOLD_PCT = 50.0;

    public OwnershipEvaluation evaluate(String targetEntityId,
                                        Collection<OwnershipEdge> edges,
                                        Set<String> directlySanctionedEntityIds) {
        if (targetEntityId == null || targetEntityId.isBlank()) {
            throw new IllegalArgumentException("targetEntityId must not be blank");
        }
        Set<String> sanctioned = directlySanctionedEntityIds == null ? Set.of() : directlySanctionedEntityIds;

        // Build reverse adjacency list: ownedEntityId -> incoming OwnershipEdges from owners
        Map<String, List<OwnershipEdge>> ownersByTarget = new HashMap<>();
        if (edges != null) {
            for (OwnershipEdge edge : edges) {
                if (edge.ownershipPercentage() <= 0.0) {
                    continue;
                }
                ownersByTarget.computeIfAbsent(edge.ownedEntityId(), k -> new ArrayList<>()).add(edge);
            }
        }

        if (sanctioned.contains(targetEntityId)) {
            return new OwnershipEvaluation(
                    targetEntityId,
                    true,
                    100.0,
                    100.0,
                    100.0,
                    0.0,
                    false,
                    List.of(new OwnershipContributionPath(List.of(targetEntityId), 100.0, true)),
                    "Target entity is directly listed on a sanctions list."
            );
        }

        CycleTracker cycleTracker = new CycleTracker();
        Map<String, Double> memoOfacPct = new HashMap<>();
        Set<String> activeStack = new LinkedHashSet<>();

        double ofacCascadePct = computeOfacBlockedPercentage(
                targetEntityId, ownersByTarget, sanctioned, activeStack, memoOfacPct, cycleTracker);

        // Also compute simple-path proportional ownership & audit paths via BFS/DFS
        List<OwnershipContributionPath> paths = new ArrayList<>();
        double directPct = 0.0;
        double indirectProportionalPct = 0.0;
        double maxSingleOwnerPct = 0.0;

        Deque<TraversalFrame> stack = new ArrayDeque<>();
        stack.push(new TraversalFrame(targetEntityId, 1.0, List.of(targetEntityId), Set.of(targetEntityId)));

        while (!stack.isEmpty()) {
            TraversalFrame frame = stack.pop();
            List<OwnershipEdge> incoming = ownersByTarget.getOrDefault(frame.entityId(), List.of());
            for (OwnershipEdge edge : incoming) {
                String ownerId = edge.ownerEntityId();
                if (frame.visitedInPath().contains(ownerId)) {
                    cycleTracker.cycleDetected = true;
                    continue;
                }

                double edgeFraction = Math.min(100.0, edge.ownershipPercentage()) / 100.0;
                double effectiveFraction = frame.accumulatedFraction() * edgeFraction;
                double effectivePct = round2(effectiveFraction * 100.0);

                List<String> nextPath = new ArrayList<>(frame.path());
                nextPath.add(ownerId);

                if (sanctioned.contains(ownerId)) {
                    boolean isDirect = frame.path().size() == 1;
                    if (isDirect) {
                        directPct += edge.ownershipPercentage();
                    } else {
                        indirectProportionalPct += effectiveFraction * 100.0;
                    }
                    maxSingleOwnerPct = Math.max(maxSingleOwnerPct, effectivePct);
                    paths.add(new OwnershipContributionPath(List.copyOf(nextPath), effectivePct, isDirect));
                } else {
                    Set<String> nextVisited = new HashSet<>(frame.visitedInPath());
                    nextVisited.add(ownerId);
                    stack.push(new TraversalFrame(ownerId, effectiveFraction, nextPath, nextVisited));
                }
            }
        }

        double totalProportionalPct = Math.min(100.0, directPct + indirectProportionalPct);
        double effectiveBlockedPct = round2(Math.min(100.0, Math.max(ofacCascadePct, totalProportionalPct)));
        boolean blocked = effectiveBlockedPct >= OFAC_BLOCKING_THRESHOLD_PCT
                || maxSingleOwnerPct >= OFAC_BLOCKING_THRESHOLD_PCT;

        String summary = blocked
                ? String.format("BLOCKED under OFAC 50%% Rule: %.2f%% aggregate sanctioned ownership (OFAC cascade=%.2f%%, direct=%.2f%%, indirect=%.2f%%).",
                effectiveBlockedPct, round2(ofacCascadePct), round2(directPct), round2(indirectProportionalPct))
                : String.format("NOT blocked under OFAC 50%% Rule: %.2f%% aggregate sanctioned ownership (< 50%%).",
                effectiveBlockedPct);

        return new OwnershipEvaluation(
                targetEntityId,
                blocked,
                effectiveBlockedPct,
                round2(maxSingleOwnerPct),
                round2(directPct),
                round2(indirectProportionalPct),
                cycleTracker.cycleDetected,
                List.copyOf(paths),
                summary
        );
    }

    private double computeOfacBlockedPercentage(String entityId,
                                                Map<String, List<OwnershipEdge>> ownersByTarget,
                                                Set<String> directlySanctioned,
                                                Set<String> activeStack,
                                                Map<String, Double> memo,
                                                CycleTracker cycleTracker) {
        if (directlySanctioned.contains(entityId)) {
            return 100.0;
        }
        if (memo.containsKey(entityId)) {
            return memo.get(entityId);
        }
        if (!activeStack.add(entityId)) {
            cycleTracker.cycleDetected = true;
            return 0.0;
        }

        double blockedShare = 0.0;
        for (OwnershipEdge edge : ownersByTarget.getOrDefault(entityId, List.of())) {
            String ownerId = edge.ownerEntityId();
            if (activeStack.contains(ownerId)) {
                cycleTracker.cycleDetected = true;
                continue;
            }
            double ownerBlockedPct = computeOfacBlockedPercentage(
                    ownerId, ownersByTarget, directlySanctioned, activeStack, memo, cycleTracker);
            if (directlySanctioned.contains(ownerId) || ownerBlockedPct >= OFAC_BLOCKING_THRESHOLD_PCT) {
                blockedShare += edge.ownershipPercentage();
            }
        }

        activeStack.remove(entityId);
        double clamped = Math.min(100.0, blockedShare);
        memo.put(entityId, clamped);
        return clamped;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static final class CycleTracker {
        boolean cycleDetected = false;
    }

    private record TraversalFrame(
            String entityId,
            double accumulatedFraction,
            List<String> path,
            Set<String> visitedInPath
    ) {}

    public record OwnershipEdge(
            String ownerEntityId,
            String ownedEntityId,
            double ownershipPercentage
    ) {}

    public record OwnershipContributionPath(
            List<String> entityChainFromTargetToOwner,
            double effectivePercentage,
            boolean directOwnership
    ) {}

    public record OwnershipEvaluation(
            String targetEntityId,
            boolean blockedByFiftyPercentRule,
            double totalSanctionedOwnershipPct,
            double maxSingleSanctionedOwnerPct,
            double directSanctionedOwnershipPct,
            double indirectSanctionedOwnershipPct,
            boolean cycleDetected,
            List<OwnershipContributionPath> contributingPaths,
            String summary
    ) {}
}
