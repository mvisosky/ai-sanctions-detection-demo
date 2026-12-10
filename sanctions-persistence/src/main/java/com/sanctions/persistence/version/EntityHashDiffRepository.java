package com.sanctions.persistence.version;

import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Repository for {@code sanction_entity_hashes} delta diffing across dataset versions
 * and {@code sanction_ownership_edges} (OFAC 50% Rule ownership graphs).
 */
@Repository
public class EntityHashDiffRepository {

    private final JdbcClient jdbcClient;
    private final JdbcTemplate jdbcTemplate;

    public EntityHashDiffRepository(JdbcClient jdbcClient, JdbcTemplate jdbcTemplate) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public int upsertBatch(String datasetVersionId, List<EntityHashEntry> entries) {
        Objects.requireNonNull(datasetVersionId, "datasetVersionId must not be null");
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        int[][] results = jdbcTemplate.batchUpdate(
                """
                INSERT INTO sanction_entity_hashes (dataset_version_id, canonical_id, content_hash)
                VALUES (?, ?, ?)
                ON CONFLICT (dataset_version_id, canonical_id)
                DO UPDATE SET content_hash = EXCLUDED.content_hash
                """,
                entries,
                500,
                (ps, entry) -> {
                    ps.setString(1, datasetVersionId);
                    ps.setString(2, entry.canonicalId());
                    ps.setString(3, entry.contentHash());
                }
        );
        int total = 0;
        for (int[] batch : results) {
            total += batch.length;
        }
        return total;
    }

    /**
     * Returns all {@code canonical_id} values that were added, modified, or removed
     * between {@code oldDatasetVersionId} and {@code newDatasetVersionId}.
     */
    public Set<String> findChangedCanonicalIds(String oldDatasetVersionId, String newDatasetVersionId) {
        List<String> ids = jdbcClient.sql("""
                SELECT COALESCE(old_h.canonical_id, new_h.canonical_id) AS canonical_id
                FROM (
                    SELECT canonical_id, content_hash
                    FROM sanction_entity_hashes
                    WHERE dataset_version_id = :oldVersionId
                ) old_h
                FULL OUTER JOIN (
                    SELECT canonical_id, content_hash
                    FROM sanction_entity_hashes
                    WHERE dataset_version_id = :newVersionId
                ) new_h
                    ON old_h.canonical_id = new_h.canonical_id
                WHERE old_h.content_hash IS DISTINCT FROM new_h.content_hash
                ORDER BY 1
                """)
                .param("oldVersionId", oldDatasetVersionId)
                .param("newVersionId", newDatasetVersionId)
                .query(String.class)
                .list();
        return new LinkedHashSet<>(ids);
    }

    /**
     * Returns all {@code canonical_id} values present in {@code oldDatasetVersionId}
     * whose content hash changed in or disappeared from {@code newDatasetVersionId}.
     */
    public Set<String> findModifiedOrRemovedCanonicalIds(String oldDatasetVersionId, String newDatasetVersionId) {
        List<String> ids = jdbcClient.sql("""
                SELECT old_h.canonical_id
                FROM sanction_entity_hashes old_h
                LEFT JOIN sanction_entity_hashes new_h
                    ON new_h.dataset_version_id = :newVersionId
                   AND new_h.canonical_id = old_h.canonical_id
                WHERE old_h.dataset_version_id = :oldVersionId
                  AND (new_h.content_hash IS NULL OR new_h.content_hash <> old_h.content_hash)
                ORDER BY old_h.canonical_id
                """)
                .param("oldVersionId", oldDatasetVersionId)
                .param("newVersionId", newDatasetVersionId)
                .query(String.class)
                .list();
        return new LinkedHashSet<>(ids);
    }

    public int insertOwnershipEdges(String datasetVersionId, List<OwnershipEdgeRecord> edges) {
        Objects.requireNonNull(datasetVersionId, "datasetVersionId must not be null");
        if (edges == null || edges.isEmpty()) {
            return 0;
        }
        int[][] results = jdbcTemplate.batchUpdate(
                """
                INSERT INTO sanction_ownership_edges (
                    edge_id,
                    dataset_version_id,
                    owner_canonical_id,
                    asset_canonical_id,
                    ownership_percentage,
                    relationship_type,
                    source_dataset
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                edges,
                500,
                (ps, edge) -> {
                    ps.setObject(1, edge.edgeId() != null ? edge.edgeId() : UUID.randomUUID());
                    ps.setString(2, datasetVersionId);
                    ps.setString(3, edge.ownerCanonicalId());
                    ps.setString(4, edge.assetCanonicalId());
                    ps.setBigDecimal(5, edge.ownershipPercentage());
                    ps.setString(6, edge.relationshipType() != null ? edge.relationshipType() : "OWNERSHIP");
                    ps.setString(7, edge.sourceDataset());
                }
        );
        int total = 0;
        for (int[] batch : results) {
            total += batch.length;
        }
        return total;
    }

    public List<OwnershipEdgeRecord> findOwnershipEdgesForAsset(String datasetVersionId, String assetCanonicalId) {
        return jdbcClient.sql("""
                SELECT * FROM sanction_ownership_edges
                WHERE dataset_version_id = :datasetVersionId
                  AND asset_canonical_id = :assetCanonicalId
                """)
                .param("datasetVersionId", datasetVersionId)
                .param("assetCanonicalId", assetCanonicalId)
                .query(this::mapEdgeRow)
                .list();
    }

    public List<OwnershipEdgeRecord> findAllOwnershipEdges(String datasetVersionId) {
        return jdbcClient.sql("""
                SELECT * FROM sanction_ownership_edges
                WHERE dataset_version_id = :datasetVersionId
                """)
                .param("datasetVersionId", datasetVersionId)
                .query(this::mapEdgeRow)
                .list();
    }

    private OwnershipEdgeRecord mapEdgeRow(ResultSet rs, int rowNum) throws SQLException {
        return new OwnershipEdgeRecord(
                getUuid(rs, "edge_id"),
                rs.getString("dataset_version_id"),
                rs.getString("owner_canonical_id"),
                rs.getString("asset_canonical_id"),
                rs.getBigDecimal("ownership_percentage"),
                rs.getString("relationship_type"),
                rs.getString("source_dataset")
        );
    }
}
