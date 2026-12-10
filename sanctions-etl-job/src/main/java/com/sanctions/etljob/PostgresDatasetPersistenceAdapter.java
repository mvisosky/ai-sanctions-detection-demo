package com.sanctions.etljob;

import com.sanctions.domain.compliance.DatasetVersionRecord;
import com.sanctions.persistence.security.RlsSessionBinder;
import com.sanctions.persistence.version.DatasetVersionRepository;
import com.sanctions.persistence.version.EntityHashDiffRepository;
import com.sanctions.persistence.version.EntityHashEntry;
import com.sanctions.persistence.version.OwnershipEdgeRecord;
import com.sanctions.persistence.version.WhitelistRepository;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PostgreSQL-backed {@link DatasetPersistencePort} coordinating {@code sanction_dataset_versions},
 * {@code sanction_entity_hashes}, {@code sanction_ownership_edges}, and RLS-scoped delta invalidation
 * of {@code merchant_customer_whitelist}.
 */
public class PostgresDatasetPersistenceAdapter implements DatasetPersistencePort {

    private static final Logger log = LoggerFactory.getLogger(PostgresDatasetPersistenceAdapter.class);

    private final DatasetVersionRepository datasetVersionRepository;
    private final EntityHashDiffRepository entityHashDiffRepository;
    private final WhitelistRepository whitelistRepository;
    private final RlsSessionBinder rlsSessionBinder;
    private final TransactionTemplate transactionTemplate;

    public PostgresDatasetPersistenceAdapter(
            DatasetVersionRepository datasetVersionRepository,
            EntityHashDiffRepository entityHashDiffRepository,
            WhitelistRepository whitelistRepository,
            RlsSessionBinder rlsSessionBinder,
            TransactionTemplate transactionTemplate
    ) {
        this.datasetVersionRepository = Objects.requireNonNull(
                datasetVersionRepository, "datasetVersionRepository must not be null");
        this.entityHashDiffRepository = Objects.requireNonNull(
                entityHashDiffRepository, "entityHashDiffRepository must not be null");
        this.whitelistRepository = Objects.requireNonNull(
                whitelistRepository, "whitelistRepository must not be null");
        this.rlsSessionBinder = Objects.requireNonNull(
                rlsSessionBinder, "rlsSessionBinder must not be null");
        this.transactionTemplate = Objects.requireNonNull(
                transactionTemplate, "transactionTemplate must not be null");
    }

    @Override
    public Optional<String> findActiveDatasetVersionId() {
        return datasetVersionRepository.findActive().map(DatasetVersionRecord::datasetVersionId);
    }

    @Override
    public void registerStagingVersion(String datasetVersionId, String physicalIndexName, String sourceTimestamp) {
        DatasetVersionRecord staging = new DatasetVersionRecord(
                datasetVersionId,
                physicalIndexName,
                sourceTimestamp,
                0L,
                "STAGING",
                Instant.now(),
                null
        );
        datasetVersionRepository.insertStaging(staging);
        log.info("Registered STAGING dataset version in PostgreSQL: datasetVersionId={}, indexName={}",
                datasetVersionId, physicalIndexName);
    }

    @Override
    public int persistEntityHashes(String datasetVersionId, List<EntityHashEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        return entityHashDiffRepository.upsertBatch(datasetVersionId, entries);
    }

    @Override
    public int persistOwnershipEdges(String datasetVersionId, List<OwnershipEdgeRecord> edges) {
        if (edges == null || edges.isEmpty()) {
            return 0;
        }
        return entityHashDiffRepository.insertOwnershipEdges(datasetVersionId, edges);
    }

    @Override
    public DeltaInvalidationSummary activateAndInvalidateDelta(
            String previousActiveVersionId,
            String newDatasetVersionId,
            long docCount
    ) {
        return Objects.requireNonNull(transactionTemplate.execute(status -> {
            datasetVersionRepository.activateVersion(newDatasetVersionId, docCount);

            if (previousActiveVersionId == null || previousActiveVersionId.isBlank()
                    || previousActiveVersionId.equals(newDatasetVersionId)) {
                log.info("Activated initial dataset version {} (docCount={}); no prior version for whitelist diff",
                        newDatasetVersionId, docCount);
                return new DeltaInvalidationSummary(previousActiveVersionId, newDatasetVersionId, 0, 0);
            }

            Set<String> modifiedOrRemoved = entityHashDiffRepository.findModifiedOrRemovedCanonicalIds(
                    previousActiveVersionId, newDatasetVersionId);
            int invalidated = 0;
            if (!modifiedOrRemoved.isEmpty()) {
                // Bind transaction-local platform admin RLS context so delta invalidation
                // spans all tenants' active merchant_customer_whitelist entries.
                rlsSessionBinder.bindPlatformAdmin();
                String reason = "ENTITY_CONTENT_HASH_CHANGED:" + newDatasetVersionId;
                invalidated = whitelistRepository.invalidateByCanonicalIds(modifiedOrRemoved, reason);
            }
            log.info("Activated dataset version {} (prior={}, changedCanonicalIds={}, invalidatedWhitelistEntries={})",
                    newDatasetVersionId, previousActiveVersionId, modifiedOrRemoved.size(), invalidated);
            return new DeltaInvalidationSummary(
                    previousActiveVersionId,
                    newDatasetVersionId,
                    modifiedOrRemoved.size(),
                    invalidated
            );
        }));
    }

    @Override
    public void markFailed(String datasetVersionId) {
        datasetVersionRepository.markFailed(datasetVersionId);
        log.warn("Marked dataset version {} as FAILED in PostgreSQL", datasetVersionId);
    }
}
