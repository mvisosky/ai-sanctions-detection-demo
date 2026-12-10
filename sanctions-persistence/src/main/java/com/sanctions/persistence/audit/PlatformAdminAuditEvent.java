package com.sanctions.persistence.audit;

import com.sanctions.domain.identity.PlatformRole;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * Immutable platform administrator action log record stored in {@code platform_admin_audit_events}.
 */
public record PlatformAdminAuditEvent(
        UUID auditEventId,
        UUID actorUserId,
        String actorEmail,
        Set<PlatformRole> actorPlatformRoles,
        String action,
        UUID targetMerchantId,
        String targetResourceType,
        String targetResourceId,
        String detailsJson,
        Instant createdAt
) {
    public PlatformAdminAuditEvent {
        actorPlatformRoles = actorPlatformRoles == null ? Set.of() : Set.copyOf(actorPlatformRoles);
    }
}
