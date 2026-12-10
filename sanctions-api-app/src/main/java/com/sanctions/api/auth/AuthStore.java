package com.sanctions.api.auth;

import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.OidcProviderConfig;
import com.sanctions.domain.identity.TenantRole;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Persistence contract for multi-tenant identity, Home Realm Discovery, Self-Signup,
 * passwordless magic links, Shopify shop-domain lookup, and M2M API keys.
 */
public interface AuthStore {

    Optional<DomainDiscoveryMatch> findVerifiedDomain(String domain);

    Optional<OidcProviderConfig> findOidcProviderByRegistrationId(String registrationId);

    List<OidcProviderConfig> findAllEnabledOidcProviders();

    Optional<UUID> findMerchantIdByShopifyDomain(String shopDomain);

    Optional<ApiKeyPrincipalMatch> findActiveApiKeyBySha256(String sha256Hex);

    void touchApiKeyLastUsed(UUID apiKeyId, Instant usedAt);

    void createMagicLink(UUID tokenId, String email, UUID merchantId, String tokenSha256, String purpose, Instant expiresAt);

    Optional<MagicLinkRecord> consumeMagicLink(String tokenSha256, Instant now);

    Optional<AuthenticatedPrincipal> findPrincipalByEmail(String email);

    SelfSignupProvisionResult provisionSelfSignupTenant(String organizationName,
                                                        String slug,
                                                        String workEmail,
                                                        String connectorHint,
                                                        int trialScreeningLimit,
                                                        int trialDays);

    record DomainDiscoveryMatch(
            UUID merchantId,
            String tenantName,
            boolean ssoEnforced,
            String registrationId,
            String providerDisplayName,
            String issuerUri
    ) {}

    record ApiKeyPrincipalMatch(
            UUID apiKeyId,
            UUID merchantId,
            String name,
            Set<String> scopes
    ) {}

    record MagicLinkRecord(
            UUID tokenId,
            String email,
            UUID merchantId,
            String purpose,
            Instant expiresAt
    ) {}

    record SelfSignupProvisionResult(
            UUID merchantId,
            UUID userId,
            String organizationName,
            String slug,
            int trialScreeningLimit,
            Instant trialEndsAt,
            Set<TenantRole> assignedRoles
    ) {}
}
