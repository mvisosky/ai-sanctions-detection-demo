package com.sanctions.persistence.audit;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.sanctions.domain.compliance.ActorType;
import com.sanctions.domain.compliance.CaseDispositionRecord;
import com.sanctions.domain.compliance.DispositionDecision;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only compliance repository for the monthly range-partitioned {@code case_dispositions} table.
 * Enforces mandatory rationale (>= 10 trimmed characters) at both application and database layers.
 */
@Repository
public class CaseDispositionRepository {

    private final JdbcClient jdbcClient;

    public CaseDispositionRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public void append(CaseDispositionRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        if (record.rationale() == null || record.rationale().trim().length() < 10) {
            throw new IllegalArgumentException("Disposition rationale must be at least 10 non-whitespace characters");
        }
        Instant createdAt = record.createdAt() != null ? record.createdAt() : Instant.now();

        jdbcClient.sql("""
                INSERT INTO case_dispositions (
                    disposition_id,
                    created_at,
                    screening_event_id,
                    screening_event_created_at,
                    triage_run_id,
                    merchant_id,
                    actor_type,
                    actor_id,
                    decision,
                    rationale,
                    overrode_ai_recommendation,
                    fulfillment_hold_id
                ) VALUES (
                    :dispositionId,
                    :createdAt,
                    :screeningEventId,
                    :screeningEventCreatedAt,
                    :triageRunId,
                    :merchantId,
                    :actorType,
                    :actorId,
                    :decision,
                    :rationale,
                    :overrodeAiRecommendation,
                    :fulfillmentHoldId
                )
                """)
                .param("dispositionId", record.dispositionId())
                .param("createdAt", toOffsetDateTime(createdAt))
                .param("screeningEventId", record.screeningEventId())
                .param("screeningEventCreatedAt", toOffsetDateTime(record.screeningEventCreatedAt()))
                .param("triageRunId", record.triageRunId())
                .param("merchantId", record.merchantId())
                .param("actorType", record.actorType().name())
                .param("actorId", record.actorId())
                .param("decision", record.decision().name())
                .param("rationale", record.rationale())
                .param("overrodeAiRecommendation", record.overrodeAiRecommendation())
                .param("fulfillmentHoldId", record.fulfillmentHoldId())
                .update();
    }

    public List<CaseDispositionRecord> findByScreeningEventId(UUID merchantId, UUID screeningEventId) {
        return jdbcClient.sql("""
                SELECT * FROM case_dispositions
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                ORDER BY created_at DESC
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .query(this::mapRow)
                .list();
    }

    public List<CaseDispositionRecord> findRecentByMerchant(UUID merchantId, int limit, int offset) {
        return jdbcClient.sql("""
                SELECT * FROM case_dispositions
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

    public OverrideTelemetrySummary getOverrideTelemetry(Instant since) {
        return jdbcClient.sql("""
                SELECT
                    COUNT(*) AS total_human_dispositions,
                    COUNT(*) FILTER (WHERE overrode_ai_recommendation = TRUE) AS ai_override_count
                FROM case_dispositions
                WHERE actor_type = 'HUMAN'
                  AND created_at >= :since
                """)
                .param("since", toOffsetDateTime(since))
                .query((rs, rowNum) -> {
                    long total = rs.getLong("total_human_dispositions");
                    long overrides = rs.getLong("ai_override_count");
                    double rate = total == 0 ? 0.0 : (double) overrides / total;
                    return new OverrideTelemetrySummary(total, overrides, rate);
                })
                .single();
    }

    private CaseDispositionRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new CaseDispositionRecord(
                getUuid(rs, "disposition_id"),
                getUuid(rs, "screening_event_id"),
                getInstant(rs, "screening_event_created_at"),
                getUuid(rs, "triage_run_id"),
                getUuid(rs, "merchant_id"),
                ActorType.valueOf(rs.getString("actor_type")),
                rs.getString("actor_id"),
                DispositionDecision.valueOf(rs.getString("decision")),
                rs.getString("rationale"),
                rs.getBoolean("overrode_ai_recommendation"),
                rs.getString("fulfillment_hold_id"),
                getInstant(rs, "created_at")
        );
    }

    public record OverrideTelemetrySummary(
            long totalHumanDispositions,
            long aiOverrideCount,
            double overrideRate
    ) {}
}
