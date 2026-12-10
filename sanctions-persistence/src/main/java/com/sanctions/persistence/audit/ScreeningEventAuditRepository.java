package com.sanctions.persistence.audit;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only compliance repository for the monthly range-partitioned {@code screening_events} table.
 * UPDATE and DELETE operations are intentionally absent and enforced at the database level
 * via {@code prevent_audit_mutation()} (SQLSTATE 42501).
 */
@Repository
public class ScreeningEventAuditRepository {

    private final JdbcClient jdbcClient;

    public ScreeningEventAuditRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public void append(ScreeningEventRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Instant createdAt = record.createdAt() != null ? record.createdAt() : Instant.now();
        String scoreBreakdown = record.scoreBreakdownJson() != null ? record.scoreBreakdownJson() : "{}";
        TransshipmentRiskLevel risk = record.transshipmentRiskLevel() != null
                ? record.transshipmentRiskLevel()
                : TransshipmentRiskLevel.LOW;

        jdbcClient.sql("""
                INSERT INTO screening_events (
                    screening_event_id,
                    created_at,
                    merchant_id,
                    connector_type,
                    external_order_id,
                    fulfillment_order_id,
                    dataset_version_id,
                    input_payload_json,
                    match_score,
                    matched_entity_id,
                    matched_canonical_id,
                    initial_status,
                    sanctioned_territory_hit,
                    sanctioned_territory_reason,
                    transshipment_risk_level,
                    score_breakdown_json,
                    stage1_latency_ms,
                    stage2_latency_ms
                ) VALUES (
                    :screeningEventId,
                    :createdAt,
                    :merchantId,
                    :connectorType,
                    :externalOrderId,
                    :fulfillmentOrderId,
                    :datasetVersionId,
                    CAST(:inputPayloadJson AS jsonb),
                    :matchScore,
                    :matchedEntityId,
                    :matchedCanonicalId,
                    :initialStatus,
                    :sanctionedTerritoryHit,
                    :sanctionedTerritoryReason,
                    :transshipmentRiskLevel,
                    CAST(:scoreBreakdownJson AS jsonb),
                    :stage1LatencyMs,
                    :stage2LatencyMs
                )
                """)
                .param("screeningEventId", record.screeningEventId())
                .param("createdAt", toOffsetDateTime(createdAt))
                .param("merchantId", record.merchantId())
                .param("connectorType", record.connectorType().name())
                .param("externalOrderId", record.externalOrderId())
                .param("fulfillmentOrderId", record.fulfillmentOrderId())
                .param("datasetVersionId", record.datasetVersionId())
                .param("inputPayloadJson", record.inputPayloadJson())
                .param("matchScore", record.matchScore())
                .param("matchedEntityId", record.matchedEntityId())
                .param("matchedCanonicalId", record.matchedCanonicalId())
                .param("initialStatus", record.initialStatus().name())
                .param("sanctionedTerritoryHit", record.sanctionedTerritoryHit())
                .param("sanctionedTerritoryReason", record.sanctionedTerritoryReason())
                .param("transshipmentRiskLevel", risk.name())
                .param("scoreBreakdownJson", scoreBreakdown)
                .param("stage1LatencyMs", record.stage1LatencyMs())
                .param("stage2LatencyMs", record.stage2LatencyMs())
                .update();
    }

    public Optional<ScreeningEventRecord> findById(UUID merchantId, UUID screeningEventId) {
        return jdbcClient.sql("""
                SELECT * FROM screening_events
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                LIMIT 1
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .query(this::mapRow)
                .optional();
    }

    public List<ScreeningEventRecord> findRecentByMerchant(UUID merchantId, int limit, int offset) {
        return jdbcClient.sql("""
                SELECT * FROM screening_events
                WHERE merchant_id = :merchantId
                ORDER BY created_at DESC
                LIMIT :limit OFFSET :offset
                """)
                .param("merchantId", merchantId)
                .param("limit", limit)
                .param("offset", offset)
                .query(this::mapRow)
                .list();
    }

    public List<ScreeningEventRecord> findByMerchantInRange(UUID merchantId, Instant fromInclusive, Instant toExclusive) {
        return jdbcClient.sql("""
                SELECT * FROM screening_events
                WHERE merchant_id = :merchantId
                  AND created_at >= :fromInclusive
                  AND created_at < :toExclusive
                ORDER BY created_at ASC
                """)
                .param("merchantId", merchantId)
                .param("fromInclusive", toOffsetDateTime(fromInclusive))
                .param("toExclusive", toOffsetDateTime(toExclusive))
                .query(this::mapRow)
                .list();
    }

    public int ensurePartitions(int monthsAhead) {
        Integer created = jdbcClient.sql("SELECT ensure_audit_partitions(:monthsAhead)")
                .param("monthsAhead", monthsAhead)
                .query(Integer.class)
                .single();
        return created == null ? 0 : created;
    }

    private ScreeningEventRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ScreeningEventRecord(
                getUuid(rs, "screening_event_id"),
                getInstant(rs, "created_at"),
                getUuid(rs, "merchant_id"),
                ConnectorType.valueOf(rs.getString("connector_type")),
                rs.getString("external_order_id"),
                rs.getString("fulfillment_order_id"),
                rs.getString("dataset_version_id"),
                rs.getString("input_payload_json"),
                rs.getDouble("match_score"),
                rs.getString("matched_entity_id"),
                rs.getString("matched_canonical_id"),
                ScreeningStatus.valueOf(rs.getString("initial_status")),
                rs.getBoolean("sanctioned_territory_hit"),
                rs.getString("sanctioned_territory_reason"),
                TransshipmentRiskLevel.valueOf(rs.getString("transshipment_risk_level")),
                rs.getString("score_breakdown_json"),
                rs.getLong("stage1_latency_ms"),
                rs.getLong("stage2_latency_ms")
        );
    }
}
