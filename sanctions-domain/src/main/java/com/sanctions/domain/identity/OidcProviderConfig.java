package com.sanctions.domain.identity;

import java.util.Map;
import java.util.UUID;

public record OidcProviderConfig(
        UUID providerId,
        UUID merchantId,
        String registrationId,
        String displayName,
        String issuerUri,
        String clientId,
        String encryptedClientSecretJson,
        String groupClaimName,
        Map<String, TenantRole> groupRoleMap,
        boolean enabled
) {
    public OidcProviderConfig {
        groupRoleMap = groupRoleMap == null ? Map.of() : Map.copyOf(groupRoleMap);
    }
}
