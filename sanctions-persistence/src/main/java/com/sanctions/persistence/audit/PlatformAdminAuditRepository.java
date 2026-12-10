package com.sanctions.persistence.audit;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getStringList;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toJsonArray;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.identity.PlatformRole;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only compliance repository for {@code platform_admin_audit_events}.
 */
@Repository
public class PlatformAdminAuditRepository {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public PlatformAdminAuditRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public UUID append(PlatformAdminAuditEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        UUID eventId = event.auditEventId() != null ? event.auditEventId() : UUID.randomUUID();
        Instant createdAt = event.createdAt() != null ? event.createdAt() : Instant.now();
        String detailsJson = event.detailsJson() != null ? event.detailsJson() : "{}";
        List<String> roleNames = event.actorPlatformRoles().stream().map(Enum::name).toList();

        jdbcClient.sql("""
                INSERT INTO platform_admin_audit_events (
                    audit_event_id,
                    actor_user_id,
                    actor_email,
                    actor_platform_roles,
                    action,
                    target_merchant_id,
                    target_resource_type,
                    target_resource_id,
                    details_json,
                    created_at
                ) VALUES (
                    :auditEventId,
                    :actorUserId,
                    :actorEmail,
                    ARRAY(SELECT jsonb_array_elements_text(CAST(:actorPlatformRolesJson AS jsonb))),
                    :action,
                    :targetMerchantId,
                    :targetResourceType,
                    :targetResourceId,
                    CAST(:detailsJson AS jsonb),
                    :createdAt
                )
                """)
                .param("auditEventId", eventId)
                .param("actorUserId", event.actorUserId())
                .param("actorEmail", event.actorEmail())
                .param("actorPlatformRolesJson", toJsonArray(objectMapper, roleNames))
                .param("action", event.action())
                .param("targetMerchantId", event.targetMerchantId())
                .param("targetResourceType", event.targetResourceType())
                .param("targetResourceId", event.targetResourceId())
                .param("detailsJson", detailsJson)
                .param("createdAt", toOffsetDateTime(createdAt))
                .update();

        return eventId;
    }

    public List<PlatformAdminAuditEvent> findRecent(int limit, int offset) {
        return jdbcClient.sql("""
                SELECT * FROM platform_admin_audit_events
                ORDER BY created_at DESC
                LIMIT :limit OFFSET :offset
                """)
                .param("limit", limit)
                .param("offset", offset)
                .query(this::mapRow)
                .list();
    }

    public List<PlatformAdminAuditEvent> findByTargetMerchant(UUID targetMerchantId, int limit) {
        return jdbcClient.sql("""
                SELECT * FROM platform_admin_audit_events
                WHERE target_merchant_id = :targetMerchantId
                ORDER BY created_at DESC
                LIMIT :limit
                """)
                .param("targetMerchantId", targetMerchantId)
                .param("limit", limit)
                .query(this::mapRow)
                .list();
    }

    private PlatformAdminAuditEvent mapRow(ResultSet rs, int rowNum) throws SQLException {
        Set<PlatformRole> roles = getStringList(rs, "actor_platform_roles").stream()
                .map(PlatformRole::valueOf)
                .collect(Collectors.toUnmodifiableSet());

        return new PlatformAdminAuditEvent(
                getUuid(rs, "audit_event_id"),
                getUuid(rs, "actor_user_id"),
                rs.getString("actor_email"),
                roles,
                rs.getString("action"),
                getUuid(rs, "target_merchant_id"),
                rs.getString("target_resource_type"),
                rs.getString("target_resource_id"),
                rs.getString("details_json"),
                getInstant(rs, "created_at")
        );
    }
}
