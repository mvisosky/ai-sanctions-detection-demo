package com.sanctions.domain.identity;

import java.util.Set;
import java.util.UUID;

public record AuthenticatedPrincipal(
        UUID userId,
        String email,
        UUID tenantId,
        Set<TenantRole> tenantRoles,
        Set<PlatformRole> platformRoles,
        AuthMethod authMethod,
        String sessionId
) {
    public AuthenticatedPrincipal {
        tenantRoles = tenantRoles == null ? Set.of() : Set.copyOf(tenantRoles);
        platformRoles = platformRoles == null ? Set.of() : Set.copyOf(platformRoles);
    }

    public boolean isPlatformAdmin() {
        return platformRoles.contains(PlatformRole.PLATFORM_ADMIN);
    }

    public boolean isPlatformStaff() {
        return !platformRoles.isEmpty();
    }
}
