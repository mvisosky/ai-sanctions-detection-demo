package com.sanctions.persistence.tenant;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getStringList;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toJsonArray;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Operational workflow repository for mutable {@code alert_work_queue} and {@code rfi_requests}.
 * Immutable compliance audit records live separately in {@code screening_events},
 * {@code triage_agent_runs}, and {@code case_dispositions}.
 */
@Repository
public class AlertWorkQueueRepository {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public AlertWorkQueueRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public AlertWorkQueueItem upsertAlert(AlertWorkQueueItem item) {
        Objects.requireNonNull(item, "item must not be null");
        UUID alertId = item.alertId() != null ? item.alertId() : UUID.randomUUID();
        String summaryJson = item.summaryJson() != null ? item.summaryJson() : "{}";
        String priority = item.priority() != null ? item.priority() : "NORMAL";
        String status = item.status() != null ? item.status() : "OPEN";

        return jdbcClient.sql("""
                INSERT INTO alert_work_queue (
                    alert_id,
                    merchant_id,
                    screening_event_id,
                    screening_event_created_at,
                    latest_triage_run_id,
                    external_order_id,
                    fulfillment_order_id,
                    fulfillment_hold_id,
                    matched_canonical_id,
                    match_score,
                    status,
                    priority,
                    assigned_to_user_id,
                    ai_recommended_action,
                    ai_confidence_score,
                    summary_json,
                    updated_at
                ) VALUES (
                    :alertId,
                    :merchantId,
                    :screeningEventId,
                    :screeningEventCreatedAt,
                    :latestTriageRunId,
                    :externalOrderId,
                    :fulfillmentOrderId,
                    :fulfillmentHoldId,
                    :matchedCanonicalId,
                    :matchScore,
                    :status,
                    :priority,
                    :assignedToUserId,
                    :aiRecommendedAction,
                    :aiConfidenceScore,
                    CAST(:summaryJson AS jsonb),
                    now()
                )
                ON CONFLICT (merchant_id, screening_event_id) DO UPDATE SET
                    latest_triage_run_id = COALESCE(EXCLUDED.latest_triage_run_id, alert_work_queue.latest_triage_run_id),
                    fulfillment_hold_id = COALESCE(EXCLUDED.fulfillment_hold_id, alert_work_queue.fulfillment_hold_id),
                    status = EXCLUDED.status,
                    priority = EXCLUDED.priority,
                    ai_recommended_action = COALESCE(EXCLUDED.ai_recommended_action, alert_work_queue.ai_recommended_action),
                    ai_confidence_score = COALESCE(EXCLUDED.ai_confidence_score, alert_work_queue.ai_confidence_score),
                    summary_json = EXCLUDED.summary_json,
                    updated_at = now()
                RETURNING *
                """)
                .param("alertId", alertId)
                .param("merchantId", item.merchantId())
                .param("screeningEventId", item.screeningEventId())
                .param("screeningEventCreatedAt", toOffsetDateTime(item.screeningEventCreatedAt()))
                .param("latestTriageRunId", item.latestTriageRunId())
                .param("externalOrderId", item.externalOrderId())
                .param("fulfillmentOrderId", item.fulfillmentOrderId())
                .param("fulfillmentHoldId", item.fulfillmentHoldId())
                .param("matchedCanonicalId", item.matchedCanonicalId())
                .param("matchScore", item.matchScore())
                .param("status", status)
                .param("priority", priority)
                .param("assignedToUserId", item.assignedToUserId())
                .param("aiRecommendedAction", item.aiRecommendedAction())
                .param("aiConfidenceScore", item.aiConfidenceScore())
                .param("summaryJson", summaryJson)
                .query(this::mapAlertRow)
                .single();
    }

    public Optional<AlertWorkQueueItem> findById(UUID merchantId, UUID alertId) {
        return jdbcClient.sql("""
                SELECT * FROM alert_work_queue
                WHERE merchant_id = :merchantId
                  AND alert_id = :alertId
                """)
                .param("merchantId", merchantId)
                .param("alertId", alertId)
                .query(this::mapAlertRow)
                .optional();
    }

    public Optional<AlertWorkQueueItem> findByScreeningEventId(UUID merchantId, UUID screeningEventId) {
        return jdbcClient.sql("""
                SELECT * FROM alert_work_queue
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .query(this::mapAlertRow)
                .optional();
    }

    public List<AlertWorkQueueItem> findByMerchant(UUID merchantId, String statusFilter, int limit, int offset) {
        if (statusFilter == null || statusFilter.isBlank()) {
            return jdbcClient.sql("""
                    SELECT * FROM alert_work_queue
                    WHERE merchant_id = :merchantId
                    ORDER BY created_at DESC
                    LIMIT :limit OFFSET :offset
                    """)
                    .param("merchantId", merchantId)
                    .param("limit", limit)
                    .param("offset", offset)
                    .query(this::mapAlertRow)
                    .list();
        }
        return jdbcClient.sql("""
                SELECT * FROM alert_work_queue
                WHERE merchant_id = :merchantId
                  AND status = :status
                ORDER BY created_at DESC
                LIMIT :limit OFFSET :offset
                """)
                .param("merchantId", merchantId)
                .param("status", statusFilter)
                .param("limit", limit)
                .param("offset", offset)
                .query(this::mapAlertRow)
                .list();
    }

    public void updateTriageOutcome(
            UUID merchantId,
            UUID screeningEventId,
            UUID triageRunId,
            String status,
            String aiRecommendedAction,
            Double aiConfidenceScore,
            String summaryJson
    ) {
        jdbcClient.sql("""
                UPDATE alert_work_queue
                SET latest_triage_run_id = :triageRunId,
                    status = :status,
                    ai_recommended_action = :aiRecommendedAction,
                    ai_confidence_score = :aiConfidenceScore,
                    summary_json = COALESCE(CAST(:summaryJson AS jsonb), summary_json),
                    updated_at = now()
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .param("triageRunId", triageRunId)
                .param("status", status)
                .param("aiRecommendedAction", aiRecommendedAction)
                .param("aiConfidenceScore", aiConfidenceScore)
                .param("summaryJson", summaryJson, Types.VARCHAR)
                .update();
    }

    public void updateFulfillmentHoldId(UUID merchantId, UUID screeningEventId, String fulfillmentHoldId) {
        jdbcClient.sql("""
                UPDATE alert_work_queue
                SET fulfillment_hold_id = :fulfillmentHoldId,
                    updated_at = now()
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .param("fulfillmentHoldId", fulfillmentHoldId)
                .update();
    }

    public void markResolved(UUID merchantId, UUID alertId, String resolvedStatus) {
        jdbcClient.sql("""
                UPDATE alert_work_queue
                SET status = :status,
                    resolved_at = now(),
                    updated_at = now()
                WHERE merchant_id = :merchantId
                  AND alert_id = :alertId
                """)
                .param("merchantId", merchantId)
                .param("alertId", alertId)
                .param("status", resolvedStatus)
                .update();
    }

    // ---- RFI Requests ----

    public RfiRequestRecord createRfiRequest(
            UUID merchantId,
            UUID alertId,
            UUID screeningEventId,
            int attemptNumber,
            List<String> requestedFields,
            String recipientEmailEnvelopeJson,
            Instant expiresAt
    ) {
        return jdbcClient.sql("""
                INSERT INTO rfi_requests (
                    merchant_id,
                    alert_id,
                    screening_event_id,
                    attempt_number,
                    requested_fields,
                    recipient_email_envelope_json,
                    expires_at
                ) VALUES (
                    :merchantId,
                    :alertId,
                    :screeningEventId,
                    :attemptNumber,
                    ARRAY(SELECT jsonb_array_elements_text(CAST(:requestedFieldsJson AS jsonb))),
                    CAST(:recipientEmailEnvelopeJson AS jsonb),
                    :expiresAt
                )
                RETURNING *
                """)
                .param("merchantId", merchantId)
                .param("alertId", alertId)
                .param("screeningEventId", screeningEventId)
                .param("attemptNumber", attemptNumber)
                .param("requestedFieldsJson", toJsonArray(objectMapper, requestedFields), Types.VARCHAR)
                .param("recipientEmailEnvelopeJson", recipientEmailEnvelopeJson, Types.VARCHAR)
                .param("expiresAt", toOffsetDateTime(expiresAt))
                .query(this::mapRfiRow)
                .single();
    }

    public int countRfiAttempts(UUID merchantId, UUID screeningEventId) {
        Integer count = jdbcClient.sql("""
                SELECT COUNT(*) FROM rfi_requests
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    public List<RfiRequestRecord> findRfisByAlert(UUID merchantId, UUID alertId) {
        return jdbcClient.sql("""
                SELECT * FROM rfi_requests
                WHERE merchant_id = :merchantId
                  AND alert_id = :alertId
                ORDER BY attempt_number DESC
                """)
                .param("merchantId", merchantId)
                .param("alertId", alertId)
                .query(this::mapRfiRow)
                .list();
    }

    private AlertWorkQueueItem mapAlertRow(ResultSet rs, int rowNum) throws SQLException {
        Double aiConfidence = rs.getObject("ai_confidence_score") == null
                ? null
                : rs.getDouble("ai_confidence_score");
        return new AlertWorkQueueItem(
                getUuid(rs, "alert_id"),
                getUuid(rs, "merchant_id"),
                getUuid(rs, "screening_event_id"),
                getInstant(rs, "screening_event_created_at"),
                getUuid(rs, "latest_triage_run_id"),
                rs.getString("external_order_id"),
                rs.getString("fulfillment_order_id"),
                rs.getString("fulfillment_hold_id"),
                rs.getString("matched_canonical_id"),
                rs.getDouble("match_score"),
                rs.getString("status"),
                rs.getString("priority"),
                getUuid(rs, "assigned_to_user_id"),
                rs.getString("ai_recommended_action"),
                aiConfidence,
                rs.getString("summary_json"),
                getInstant(rs, "created_at"),
                getInstant(rs, "updated_at"),
                getInstant(rs, "resolved_at")
        );
    }

    private RfiRequestRecord mapRfiRow(ResultSet rs, int rowNum) throws SQLException {
        return new RfiRequestRecord(
                getUuid(rs, "rfi_id"),
                getUuid(rs, "merchant_id"),
                getUuid(rs, "alert_id"),
                getUuid(rs, "screening_event_id"),
                rs.getInt("attempt_number"),
                getStringList(rs, "requested_fields"),
                rs.getString("recipient_email_envelope_json"),
                rs.getString("status"),
                rs.getString("response_payload_envelope_json"),
                getInstant(rs, "sent_at"),
                getInstant(rs, "expires_at"),
                getInstant(rs, "responded_at")
        );
    }

    public record AlertWorkQueueItem(
            UUID alertId,
            UUID merchantId,
            UUID screeningEventId,
            Instant screeningEventCreatedAt,
            UUID latestTriageRunId,
            String externalOrderId,
            String fulfillmentOrderId,
            String fulfillmentHoldId,
            String matchedCanonicalId,
            double matchScore,
            String status,
            String priority,
            UUID assignedToUserId,
            String aiRecommendedAction,
            Double aiConfidenceScore,
            String summaryJson,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt
    ) {}

    public record RfiRequestRecord(
            UUID rfiId,
            UUID merchantId,
            UUID alertId,
            UUID screeningEventId,
            int attemptNumber,
            List<String> requestedFields,
            String recipientEmailEnvelopeJson,
            String status,
            String responsePayloadEnvelopeJson,
            Instant sentAt,
            Instant expiresAt,
            Instant respondedAt
    ) {
        public RfiRequestRecord {
            requestedFields = requestedFields == null ? List.of() : List.copyOf(requestedFields);
        }
    }
}
