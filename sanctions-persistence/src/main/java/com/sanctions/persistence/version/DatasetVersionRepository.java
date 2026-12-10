package com.sanctions.persistence.version;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.sanctions.domain.compliance.DatasetVersionRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Repository managing versioned OpenSanctions dataset lifecycle ({@code sanction_dataset_versions}).
 */
@Repository
public class DatasetVersionRepository {

    private final JdbcClient jdbcClient;

    public DatasetVersionRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public void insertStaging(DatasetVersionRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Instant createdAt = record.createdAt() != null ? record.createdAt() : Instant.now();

        jdbcClient.sql("""
                INSERT INTO sanction_dataset_versions (
                    dataset_version_id,
                    index_name,
                    source_timestamp,
                    doc_count,
                    status,
                    created_at,
                    activated_at
                ) VALUES (
                    :datasetVersionId,
                    :indexName,
                    :sourceTimestamp,
                    :docCount,
                    :status,
                    :createdAt,
                    :activatedAt
                )
                ON CONFLICT (dataset_version_id) DO UPDATE SET
                    index_name = EXCLUDED.index_name,
                    source_timestamp = EXCLUDED.source_timestamp,
                    doc_count = EXCLUDED.doc_count,
                    status = EXCLUDED.status
                """)
                .param("datasetVersionId", record.datasetVersionId())
                .param("indexName", record.indexName())
                .param("sourceTimestamp", record.sourceTimestamp())
                .param("docCount", record.docCount())
                .param("status", record.status() != null ? record.status() : "STAGING")
                .param("createdAt", toOffsetDateTime(createdAt))
                .param("activatedAt", toOffsetDateTime(record.activatedAt()))
                .update();
    }

    @Transactional
    public void activateVersion(String datasetVersionId, long docCount) {
        jdbcClient.sql("""
                UPDATE sanction_dataset_versions
                SET status = 'RETIRED'
                WHERE status = 'ACTIVE'
                  AND dataset_version_id <> :datasetVersionId
                """)
                .param("datasetVersionId", datasetVersionId)
                .update();

        jdbcClient.sql("""
                UPDATE sanction_dataset_versions
                SET status = 'ACTIVE',
                    doc_count = :docCount,
                    activated_at = now()
                WHERE dataset_version_id = :datasetVersionId
                """)
                .param("datasetVersionId", datasetVersionId)
                .param("docCount", docCount)
                .update();
    }

    public void markFailed(String datasetVersionId) {
        jdbcClient.sql("""
                UPDATE sanction_dataset_versions
                SET status = 'FAILED'
                WHERE dataset_version_id = :datasetVersionId
                """)
                .param("datasetVersionId", datasetVersionId)
                .update();
    }

    public Optional<DatasetVersionRecord> findActive() {
        return jdbcClient.sql("""
                SELECT * FROM sanction_dataset_versions
                WHERE status = 'ACTIVE'
                ORDER BY activated_at DESC NULLS LAST, created_at DESC
                LIMIT 1
                """)
                .query(this::mapRow)
                .optional();
    }

    public Optional<DatasetVersionRecord> findById(String datasetVersionId) {
        return jdbcClient.sql("""
                SELECT * FROM sanction_dataset_versions
                WHERE dataset_version_id = :datasetVersionId
                """)
                .param("datasetVersionId", datasetVersionId)
                .query(this::mapRow)
                .optional();
    }

    public List<DatasetVersionRecord> findRecent(int limit) {
        return jdbcClient.sql("""
                SELECT * FROM sanction_dataset_versions
                ORDER BY created_at DESC
                LIMIT :limit
                """)
                .param("limit", limit)
                .query(this::mapRow)
                .list();
    }

    private DatasetVersionRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new DatasetVersionRecord(
                rs.getString("dataset_version_id"),
                rs.getString("index_name"),
                rs.getString("source_timestamp"),
                rs.getLong("doc_count"),
                rs.getString("status"),
                getInstant(rs, "created_at"),
                getInstant(rs, "activated_at")
        );
    }
}
