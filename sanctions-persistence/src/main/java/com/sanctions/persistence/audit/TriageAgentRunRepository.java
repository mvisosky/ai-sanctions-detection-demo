package com.sanctions.persistence.audit;

import static com.sanctions.persistence.support.PgJdbcSupport.fromJson;
import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getStringList;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toJson;
import static com.sanctions.persistence.support.PgJdbcSupport.toJsonArray;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.triage.DispositionMemo;
import com.sanctions.domain.triage.PolicyDecision;
import com.sanctions.domain.triage.PolicyRuleId;
import com.sanctions.domain.triage.ToolExecutionRecord;
import com.sanctions.domain.triage.TriageRunRecord;
import com.sanctions.domain.triage.TriageState;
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
 * Append-only compliance repository for the monthly range-partitioned {@code triage_agent_runs} table.
 */
@Repository
public class TriageAgentRunRepository {

    private static final TypeReference<List<ToolExecutionRecord>> TOOL_LEDGER_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public TriageAgentRunRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public void append(TriageRunRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Instant createdAt = record.createdAt() != null ? record.createdAt() : Instant.now();
        List<String> ruleNames = record.triggeredRuleIds().stream().map(Enum::name).toList();

        jdbcClient.sql("""
                INSERT INTO triage_agent_runs (
                    triage_run_id,
                    created_at,
                    screening_event_id,
                    screening_event_created_at,
                    merchant_id,
                    model_provider,
                    model_version,
                    system_prompt_sha256,
                    tool_ledger,
                    raw_disposition_memo,
                    citation_verification_valid,
                    citation_verification_errors,
                    policy_config_snapshot,
                    policy_decision,
                    target_state,
                    triggered_rule_ids
                ) VALUES (
                    :triageRunId,
                    :createdAt,
                    :screeningEventId,
                    :screeningEventCreatedAt,
                    :merchantId,
                    :modelProvider,
                    :modelVersion,
                    :systemPromptSha256,
                    CAST(:toolLedgerJson AS jsonb),
                    CAST(:rawDispositionMemoJson AS jsonb),
                    :citationVerificationValid,
                    CAST(:citationVerificationErrorsJson AS jsonb),
                    CAST(:policyConfigSnapshotJson AS jsonb),
                    CAST(:policyDecisionJson AS jsonb),
                    :targetState,
                    ARRAY(SELECT jsonb_array_elements_text(CAST(:triggeredRuleIdsJson AS jsonb)))
                )
                """)
                .param("triageRunId", record.triageRunId())
                .param("createdAt", toOffsetDateTime(createdAt))
                .param("screeningEventId", record.screeningEventId())
                .param("screeningEventCreatedAt", toOffsetDateTime(record.screeningEventCreatedAt()))
                .param("merchantId", record.merchantId())
                .param("modelProvider", record.modelProvider())
                .param("modelVersion", record.modelVersion())
                .param("systemPromptSha256", record.systemPromptSha256())
                .param("toolLedgerJson", toJson(objectMapper, record.toolLedger()), Types.VARCHAR)
                .param("rawDispositionMemoJson", toJson(objectMapper, record.rawDispositionMemo()), Types.VARCHAR)
                .param("citationVerificationValid", record.citationVerificationValid())
                .param("citationVerificationErrorsJson", toJson(objectMapper, record.citationVerificationErrors()), Types.VARCHAR)
                .param("policyConfigSnapshotJson", toJson(objectMapper, record.policyConfigSnapshot()), Types.VARCHAR)
                .param("policyDecisionJson", toJson(objectMapper, record.policyDecision()), Types.VARCHAR)
                .param("targetState", record.targetState().name())
                .param("triggeredRuleIdsJson", toJsonArray(objectMapper, ruleNames), Types.VARCHAR)
                .update();
    }

    public Optional<TriageRunRecord> findById(UUID merchantId, UUID triageRunId) {
        return jdbcClient.sql("""
                SELECT * FROM triage_agent_runs
                WHERE merchant_id = :merchantId
                  AND triage_run_id = :triageRunId
                LIMIT 1
                """)
                .param("merchantId", merchantId)
                .param("triageRunId", triageRunId)
                .query(this::mapRow)
                .optional();
    }

    public List<TriageRunRecord> findByScreeningEventId(UUID merchantId, UUID screeningEventId) {
        return jdbcClient.sql("""
                SELECT * FROM triage_agent_runs
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                ORDER BY created_at DESC
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .query(this::mapRow)
                .list();
    }

    public Optional<TriageRunRecord> findLatestByScreeningEventId(UUID merchantId, UUID screeningEventId) {
        return jdbcClient.sql("""
                SELECT * FROM triage_agent_runs
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                ORDER BY created_at DESC
                LIMIT 1
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .query(this::mapRow)
                .optional();
    }

    public CitationTelemetrySummary getCitationTelemetry(Instant since) {
        return jdbcClient.sql("""
                SELECT
                    COUNT(*) AS total_runs,
                    COUNT(*) FILTER (WHERE citation_verification_valid = FALSE) AS invalid_citation_runs
                FROM triage_agent_runs
                WHERE created_at >= :since
                """)
                .param("since", toOffsetDateTime(since))
                .query((rs, rowNum) -> {
                    long total = rs.getLong("total_runs");
                    long invalid = rs.getLong("invalid_citation_runs");
                    double failureRate = total == 0 ? 0.0 : (double) invalid / total;
                    return new CitationTelemetrySummary(total, invalid, failureRate);
                })
                .single();
    }

    public record CitationTelemetrySummary(
            long totalRuns,
            long invalidCitationRuns,
            double failureRate
    ) {}

    private TriageRunRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        List<ToolExecutionRecord> toolLedger = readList(rs.getString("tool_ledger"), TOOL_LEDGER_TYPE);
        List<String> verificationErrors = readList(rs.getString("citation_verification_errors"), STRING_LIST_TYPE);
        DispositionMemo memo = fromJson(objectMapper, rs.getString("raw_disposition_memo"), DispositionMemo.class);
        MerchantPolicyConfig policySnapshot = fromJson(objectMapper, rs.getString("policy_config_snapshot"), MerchantPolicyConfig.class);
        PolicyDecision policyDecision = fromJson(objectMapper, rs.getString("policy_decision"), PolicyDecision.class);
        List<PolicyRuleId> triggeredRuleIds = getStringList(rs, "triggered_rule_ids").stream()
                .map(PolicyRuleId::valueOf)
                .toList();

        return new TriageRunRecord(
                getUuid(rs, "triage_run_id"),
                getUuid(rs, "screening_event_id"),
                getInstant(rs, "screening_event_created_at"),
                getUuid(rs, "merchant_id"),
                rs.getString("model_provider"),
                rs.getString("model_version"),
                rs.getString("system_prompt_sha256"),
                toolLedger,
                memo,
                rs.getBoolean("citation_verification_valid"),
                verificationErrors,
                policySnapshot,
                policyDecision,
                TriageState.valueOf(rs.getString("target_state")),
                triggeredRuleIds,
                getInstant(rs, "created_at")
        );
    }

    private <T> List<T> readList(String json, TypeReference<List<T>> typeRef) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, typeRef);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize JSONB list column", e);
        }
    }
}
