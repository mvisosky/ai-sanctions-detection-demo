package com.sanctions.persistence.outbox;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.sanctions.domain.billing.ConnectorType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Transactional outbox repository supporting idempotent webhook ingestion,
 * lock-free parallel worker claiming via {@code FOR UPDATE SKIP LOCKED},
 * exponential retry scheduling, and dead-letter queueing.
 */
@Repository
public class WebhookOutboxRepository {

    private final JdbcClient jdbcClient;

    public WebhookOutboxRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    /**
     * Enqueues a webhook event idempotently keyed by {@code (connector_type, external_webhook_id)}.
     *
     * @return the newly generated {@code outbox_id}, or {@link Optional#empty()} if a duplicate
     *         webhook with the same connector type and external ID was already recorded.
     */
    public Optional<UUID> enqueueIdempotent(
            UUID merchantId,
            ConnectorType connectorType,
            String externalWebhookId,
            String topic,
            String payloadEnvelopeJson
    ) {
        return enqueueIdempotent(merchantId, connectorType, externalWebhookId, topic, payloadEnvelopeJson, 5);
    }

    public Optional<UUID> enqueueIdempotent(
            UUID merchantId,
            ConnectorType connectorType,
            String externalWebhookId,
            String topic,
            String payloadEnvelopeJson,
            int maxRetries
    ) {
        Objects.requireNonNull(connectorType, "connectorType must not be null");
        Objects.requireNonNull(externalWebhookId, "externalWebhookId must not be null");
        Objects.requireNonNull(topic, "topic must not be null");
        Objects.requireNonNull(payloadEnvelopeJson, "payloadEnvelopeJson must not be null");

        return jdbcClient.sql("""
                INSERT INTO webhook_outbox (
                    merchant_id,
                    connector_type,
                    external_webhook_id,
                    topic,
                    payload_envelope_json,
                    max_retries
                ) VALUES (
                    :merchantId,
                    :connectorType,
                    :externalWebhookId,
                    :topic,
                    CAST(:payloadEnvelopeJson AS jsonb),
                    :maxRetries
                )
                ON CONFLICT (connector_type, external_webhook_id) DO NOTHING
                RETURNING outbox_id
                """)
                .param("merchantId", merchantId)
                .param("connectorType", connectorType.name())
                .param("externalWebhookId", externalWebhookId)
                .param("topic", topic)
                .param("payloadEnvelopeJson", payloadEnvelopeJson)
                .param("maxRetries", maxRetries)
                .query(UUID.class)
                .optional();
    }

    /**
     * Atomically claims up to {@code batchSize} due {@code PENDING} records using
     * {@code FOR UPDATE SKIP LOCKED}, transitioning them to {@code PROCESSING}.
     */
    public List<WebhookOutboxRecord> claimBatchForProcessing(String workerId, int batchSize) {
        Objects.requireNonNull(workerId, "workerId must not be null");
        if (batchSize <= 0) {
            return List.of();
        }
        return jdbcClient.sql("""
                WITH claimed AS (
                    SELECT outbox_id
                    FROM webhook_outbox
                    WHERE status = 'PENDING'
                      AND next_attempt_at <= now()
                    ORDER BY next_attempt_at ASC, created_at ASC
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE webhook_outbox w
                SET status = 'PROCESSING',
                    locked_at = now(),
                    locked_by = :workerId
                FROM claimed
                WHERE w.outbox_id = claimed.outbox_id
                RETURNING w.*
                """)
                .param("batchSize", batchSize)
                .param("workerId", workerId)
                .query(this::mapRow)
                .list();
    }

    public void markCompleted(UUID outboxId) {
        jdbcClient.sql("""
                UPDATE webhook_outbox
                SET status = 'COMPLETED',
                    completed_at = now(),
                    locked_at = NULL,
                    locked_by = NULL,
                    last_error = NULL
                WHERE outbox_id = :outboxId
                """)
                .param("outboxId", outboxId)
                .update();
    }

    /**
     * Increments retry count and either reschedules the record to {@code PENDING} after {@code backoff}
     * or moves it permanently to {@code DEAD_LETTER} once {@code max_retries} is reached.
     */
    public OutboxStatus markRetryOrDeadLetter(UUID outboxId, String errorMessage, Duration backoff) {
        Instant nextAttemptAt = Instant.now().plus(backoff == null ? Duration.ofSeconds(30) : backoff);
        String resultingStatus = jdbcClient.sql("""
                UPDATE webhook_outbox
                SET retry_count = retry_count + 1,
                    last_error = :errorMessage,
                    status = CASE
                        WHEN retry_count + 1 >= max_retries THEN 'DEAD_LETTER'
                        ELSE 'PENDING'
                    END,
                    next_attempt_at = CASE
                        WHEN retry_count + 1 >= max_retries THEN next_attempt_at
                        ELSE :nextAttemptAt
                    END,
                    locked_at = NULL,
                    locked_by = NULL
                WHERE outbox_id = :outboxId
                RETURNING status
                """)
                .param("outboxId", outboxId)
                .param("errorMessage", errorMessage)
                .param("nextAttemptAt", toOffsetDateTime(nextAttemptAt))
                .query(String.class)
                .single();
        return OutboxStatus.valueOf(resultingStatus);
    }

    public void markDeadLetter(UUID outboxId, String errorMessage) {
        jdbcClient.sql("""
                UPDATE webhook_outbox
                SET status = 'DEAD_LETTER',
                    last_error = :errorMessage,
                    locked_at = NULL,
                    locked_by = NULL
                WHERE outbox_id = :outboxId
                """)
                .param("outboxId", outboxId)
                .param("errorMessage", errorMessage)
                .update();
    }

    public int requeueStaleProcessing(Duration staleAfter) {
        Instant cutoff = Instant.now().minus(staleAfter);
        return jdbcClient.sql("""
                UPDATE webhook_outbox
                SET status = 'PENDING',
                    locked_at = NULL,
                    locked_by = NULL,
                    next_attempt_at = now()
                WHERE status = 'PROCESSING'
                  AND locked_at < :cutoff
                """)
                .param("cutoff", toOffsetDateTime(cutoff))
                .update();
    }

    public Optional<WebhookOutboxRecord> findById(UUID outboxId) {
        return jdbcClient.sql("SELECT * FROM webhook_outbox WHERE outbox_id = :outboxId")
                .param("outboxId", outboxId)
                .query(this::mapRow)
                .optional();
    }

    public List<WebhookOutboxRecord> findDeadLetters(int limit) {
        return jdbcClient.sql("""
                SELECT * FROM webhook_outbox
                WHERE status = 'DEAD_LETTER'
                ORDER BY created_at DESC
                LIMIT :limit
                """)
                .param("limit", limit)
                .query(this::mapRow)
                .list();
    }

    public OutboxBacklogStats getBacklogStats() {
        return jdbcClient.sql("""
                SELECT
                    COUNT(*) FILTER (WHERE status = 'PENDING') AS pending_count,
                    COUNT(*) FILTER (WHERE status = 'PROCESSING') AS processing_count,
                    COUNT(*) FILTER (WHERE status = 'DEAD_LETTER') AS dead_letter_count,
                    COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed_count
                FROM webhook_outbox
                """)
                .query((rs, rowNum) -> new OutboxBacklogStats(
                        rs.getLong("pending_count"),
                        rs.getLong("processing_count"),
                        rs.getLong("dead_letter_count"),
                        rs.getLong("completed_count")
                ))
                .single();
    }

    private WebhookOutboxRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new WebhookOutboxRecord(
                getUuid(rs, "outbox_id"),
                getUuid(rs, "merchant_id"),
                ConnectorType.valueOf(rs.getString("connector_type")),
                rs.getString("external_webhook_id"),
                rs.getString("topic"),
                rs.getString("payload_envelope_json"),
                OutboxStatus.valueOf(rs.getString("status")),
                rs.getInt("retry_count"),
                rs.getInt("max_retries"),
                getInstant(rs, "next_attempt_at"),
                getInstant(rs, "locked_at"),
                rs.getString("locked_by"),
                getInstant(rs, "completed_at"),
                rs.getString("last_error"),
                getInstant(rs, "created_at")
        );
    }

    public record OutboxBacklogStats(
            long pendingCount,
            long processingCount,
            long deadLetterCount,
            long completedCount
    ) {}
}
