package com.sanctions.etljob;

import com.sanctions.persistence.version.EntityHashEntry;
import com.sanctions.persistence.version.OwnershipEdgeRecord;
import java.util.List;
import java.util.Optional;

/**
 * Persistence boundary for recording OpenSanctions dataset versions, canonical entity hashes,
 * OFAC 50% Rule ownership edges, and post-swap delta whitelist invalidations.
 */
public interface DatasetPersistencePort {

    Optional<String> findActiveDatasetVersionId();

    void registerStagingVersion(String datasetVersionId, String physicalIndexName, String sourceTimestamp);

    int persistEntityHashes(String datasetVersionId, List<EntityHashEntry> entries);

    int persistOwnershipEdges(String datasetVersionId, List<OwnershipEdgeRecord> edges);

    DeltaInvalidationSummary activateAndInvalidateDelta(
            String previousActiveVersionId,
            String newDatasetVersionId,
            long docCount
    );

    void markFailed(String datasetVersionId);

    record DeltaInvalidationSummary(
            String previousActiveVersionId,
            String activatedVersionId,
            int changedCanonicalIdsCount,
            int invalidatedWhitelistEntries
    ) {}

    /**
     * No-op implementation used for {@code --dry-run} or {@code --skip-db} executions.
     */
    DatasetPersistencePort NO_OP = new DatasetPersistencePort() {
        @Override
        public Optional<String> findActiveDatasetVersionId() {
            return Optional.empty();
        }

        @Override
        public void registerStagingVersion(String datasetVersionId, String physicalIndexName, String sourceTimestamp) {
            // no-op
        }

        @Override
        public int persistEntityHashes(String datasetVersionId, List<EntityHashEntry> entries) {
            return 0;
        }

        @Override
        public int persistOwnershipEdges(String datasetVersionId, List<OwnershipEdgeRecord> edges) {
            return 0;
        }

        @Override
        public DeltaInvalidationSummary activateAndInvalidateDelta(
                String previousActiveVersionId,
                String newDatasetVersionId,
                long docCount
        ) {
            return new DeltaInvalidationSummary(previousActiveVersionId, newDatasetVersionId, 0, 0);
        }

        @Override
        public void markFailed(String datasetVersionId) {
            // no-op
        }
    };
}
