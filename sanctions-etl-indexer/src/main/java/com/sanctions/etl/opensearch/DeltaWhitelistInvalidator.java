package com.sanctions.etl.opensearch;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Diffs {@code content_hash} per {@code canonical_id} between the previous active OpenSanctions
 * dataset version and the newly ingested dataset version so that only affected merchant whitelist
 * entries are invalidated and queued for delta re-screening.
 */
public class DeltaWhitelistInvalidator {

    /**
     * Callback port for persisting whitelist invalidations (e.g., backed by PostgreSQL repository).
     */
    @FunctionalInterface
    public interface WhitelistInvalidationSink {
        int invalidateByCanonicalIds(Set<String> canonicalIds, String newDatasetVersionId, String reason);
    }

    public DeltaDiff computeDelta(
            Map<String, String> previousHashesByCanonicalId,
            Map<String, String> newHashesByCanonicalId
    ) {
        Map<String, String> prev = previousHashesByCanonicalId == null ? Map.of() : previousHashesByCanonicalId;
        Map<String, String> next = newHashesByCanonicalId == null ? Map.of() : newHashesByCanonicalId;

        Set<String> added = new LinkedHashSet<>();
        Set<String> modified = new LinkedHashSet<>();
        Set<String> removed = new LinkedHashSet<>();
        long unchanged = 0;

        for (Map.Entry<String, String> entry : next.entrySet()) {
            String canonicalId = entry.getKey();
            String newHash = entry.getValue();
            String oldHash = prev.get(canonicalId);
            if (oldHash == null) {
                added.add(canonicalId);
            } else if (!Objects.equals(oldHash, newHash)) {
                modified.add(canonicalId);
            } else {
                unchanged++;
            }
        }

        for (String oldCanonicalId : prev.keySet()) {
            if (!next.containsKey(oldCanonicalId)) {
                removed.add(oldCanonicalId);
            }
        }

        Set<String> toInvalidate = new LinkedHashSet<>(modified);
        toInvalidate.addAll(removed);

        return new DeltaDiff(
                Collections.unmodifiableSet(added),
                Collections.unmodifiableSet(modified),
                Collections.unmodifiableSet(removed),
                Collections.unmodifiableSet(toInvalidate),
                unchanged
        );
    }

    public InvalidationResult diffAndInvalidate(
            Map<String, String> previousHashesByCanonicalId,
            Map<String, String> newHashesByCanonicalId,
            String newDatasetVersionId,
            WhitelistInvalidationSink sink
    ) {
        Objects.requireNonNull(newDatasetVersionId, "newDatasetVersionId must not be null");
        DeltaDiff diff = computeDelta(previousHashesByCanonicalId, newHashesByCanonicalId);
        int invalidatedCount = 0;
        if (!diff.canonicalIdsToInvalidate().isEmpty() && sink != null) {
            String reason = "ENTITY_CONTENT_HASH_CHANGED:" + newDatasetVersionId;
            invalidatedCount = sink.invalidateByCanonicalIds(
                    diff.canonicalIdsToInvalidate(), newDatasetVersionId, reason);
        }
        return new InvalidationResult(newDatasetVersionId, diff, invalidatedCount);
    }

    public record DeltaDiff(
            Set<String> addedCanonicalIds,
            Set<String> modifiedCanonicalIds,
            Set<String> removedCanonicalIds,
            Set<String> canonicalIdsToInvalidate,
            long unchangedCount
    ) {}

    public record InvalidationResult(
            String datasetVersionId,
            DeltaDiff diff,
            int invalidatedWhitelistEntries
    ) {}
}
