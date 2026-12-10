package com.sanctions.api.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.PricingTier;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.identity.AuthMethod;
import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.OidcProviderConfig;
import com.sanctions.domain.identity.OnboardingSource;
import com.sanctions.domain.identity.PlatformRole;
import com.sanctions.domain.identity.TenantRole;
import com.sanctions.domain.identity.TenantStatus;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * PostgreSQL {@link JdbcClient} implementation of {@link AuthStore} against Flyway V002 &amp; V011 schema.
 */
@Repository
public class JdbcAuthStore implements AuthStore {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public JdbcAuthStore(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
    }

    @Override
    public Optional<DomainDiscoveryMatch> findVerifiedDomain(String domain) {
        if (domain == null || domain.isBlank()) {
            return Optional.empty();
        }
        return jdbcClient.sql("""
                SELECT d.merchant_id,
                       m.name AS tenant_name,
                       m.sso_enforced,
                       p.registration_id,
                       p.display_name AS provider_display_name,
                       p.issuer_uri
                FROM tenant_verified_domains d
                JOIN merchants m ON m.merchant_id = d.merchant_id
                LEFT JOIN tenant_oidc_providers p
                       ON p.merchant_id = d.merchant_id AND p.enabled = TRUE
                WHERE lower(d.domain) = lower(:domain)
                  AND d.verified = TRUE
                ORDER BY p.created_at ASC
                LIMIT 1
                """)
                .param("domain", domain.trim().toLowerCase())
                .query((rs, rowNum) -> new DomainDiscoveryMatch(
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("tenant_name"),
                        rs.getBoolean("sso_enforced"),
                        rs.getString("registration_id"),
                        rs.getString("provider_display_name"),
                        rs.getString("issuer_uri")
                ))
                .optional();
    }

    @Override
    public Optional<OidcProviderConfig> findOidcProviderByRegistrationId(String registrationId) {
        return jdbcClient.sql("""
                SELECT provider_id, merchant_id, registration_id, display_name,
                       issuer_uri, client_id, encrypted_client_secret_json::text AS secret_json,
                       group_claim_name, group_role_map_json::text AS role_map_json, enabled
                FROM tenant_oidc_providers
                WHERE registration_id = :registrationId
                  AND enabled = TRUE
                """)
                .param("registrationId", registrationId)
                .query(this::mapOidcProvider)
                .optional();
    }

    @Override
    public List<OidcProviderConfig> findAllEnabledOidcProviders() {
        return jdbcClient.sql("""
                SELECT provider_id, merchant_id, registration_id, display_name,
                       issuer_uri, client_id, encrypted_client_secret_json::text AS secret_json,
                       group_claim_name, group_role_map_json::text AS role_map_json, enabled
                FROM tenant_oidc_providers
                WHERE enabled = TRUE
                """)
                .query(this::mapOidcProvider)
                .list();
    }

    @Override
    public Optional<UUID> findMerchantIdByShopifyDomain(String shopDomain) {
        if (shopDomain == null || shopDomain.isBlank()) {
            return Optional.empty();
        }
        return jdbcClient.sql("""
                SELECT merchant_id
                FROM connector_installations
                WHERE connector_type = 'SHOPIFY'
                  AND lower(external_shop_domain) = lower(:shopDomain)
                  AND status = 'ACTIVE'
                LIMIT 1
                """)
                .param("shopDomain", shopDomain.trim().toLowerCase())
                .query((rs, rowNum) -> rs.getObject("merchant_id", UUID.class))
                .optional();
    }

    @Override
    public Optional<ApiKeyPrincipalMatch> findActiveApiKeyBySha256(String sha256Hex) {
        return jdbcClient.sql("""
                SELECT api_key_id, merchant_id, name, scopes
                FROM tenant_api_keys
                WHERE key_sha256 = :sha256
                  AND revoked_at IS NULL
                  AND (expires_at IS NULL OR expires_at > now())
                LIMIT 1
                """)
                .param("sha256", sha256Hex)
                .query((rs, rowNum) -> new ApiKeyPrincipalMatch(
                        rs.getObject("api_key_id", UUID.class),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("name"),
                        readStringSet(rs, "scopes")
                ))
                .optional();
    }

    @Override
    public void touchApiKeyLastUsed(UUID apiKeyId, Instant usedAt) {
        jdbcClient.sql("UPDATE tenant_api_keys SET last_used_at = :usedAt WHERE api_key_id = :apiKeyId")
                .param("usedAt", OffsetDateTime.ofInstant(usedAt, ZoneOffset.UTC))
                .param("apiKeyId", apiKeyId)
                .update();
    }

    @Override
    public void createMagicLink(UUID tokenId, String email, UUID merchantId, String tokenSha256, String purpose, Instant expiresAt) {
        jdbcClient.sql("""
                INSERT INTO auth_magic_links (token_id, email, merchant_id, token_sha256, purpose, expires_at)
                VALUES (:tokenId, :email, :merchantId, :tokenSha256, :purpose, :expiresAt)
                """)
                .param("tokenId", tokenId)
                .param("email", email.trim().toLowerCase())
                .param("merchantId", merchantId)
                .param("tokenSha256", tokenSha256)
                .param("purpose", purpose)
                .param("expiresAt", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
                .update();
    }

    @Override
    @Transactional
    public Optional<MagicLinkRecord> consumeMagicLink(String tokenSha256, Instant now) {
        return jdbcClient.sql("""
                UPDATE auth_magic_links
                SET consumed_at = :now
                WHERE token_sha256 = :tokenSha256
                  AND consumed_at IS NULL
                  AND expires_at > :now
                RETURNING token_id, email, merchant_id, purpose, expires_at
                """)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("tokenSha256", tokenSha256)
                .query((rs, rowNum) -> new MagicLinkRecord(
                        rs.getObject("token_id", UUID.class),
                        rs.getString("email"),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("purpose"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()
                ))
                .optional();
    }

    @Override
    public Optional<AuthenticatedPrincipal> findPrincipalByEmail(String email) {
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }
        return jdbcClient.sql("""
                SELECT u.user_id, u.email, u.platform_roles,
                       tm.merchant_id, tm.roles AS tenant_roles
                FROM users u
                LEFT JOIN tenant_memberships tm ON tm.user_id = u.user_id
                WHERE lower(u.email) = lower(:email)
                  AND u.active = TRUE
                ORDER BY tm.created_at ASC
                LIMIT 1
                """)
                .param("email", email.trim().toLowerCase())
                .query((rs, rowNum) -> {
                    Set<PlatformRole> platformRoles = new LinkedHashSet<>();
                    for (String r : readStringSet(rs, "platform_roles")) {
                        platformRoles.add(PlatformRole.valueOf(r));
                    }
                    Set<TenantRole> tenantRoles = new LinkedHashSet<>();
                    for (String r : readStringSet(rs, "tenant_roles")) {
                        tenantRoles.add(TenantRole.valueOf(r));
                    }
                    return new AuthenticatedPrincipal(
                            rs.getObject("user_id", UUID.class),
                            rs.getString("email"),
                            rs.getObject("merchant_id", UUID.class),
                            tenantRoles,
                            platformRoles,
                            AuthMethod.MAGIC_LINK,
                            UUID.randomUUID().toString()
                    );
                })
                .optional();
    }

    @Override
    @Transactional
    public SelfSignupProvisionResult provisionSelfSignupTenant(String organizationName,
                                                               String slug,
                                                               String workEmail,
                                                               String connectorHint,
                                                               int trialScreeningLimit,
                                                               int trialDays) {
        UUID merchantId = UUID.randomUUID();
        Instant now = Instant.now();
        Instant trialEndsAt = now.plus(trialDays, ChronoUnit.DAYS);
        String uniqueSlug = slug + "-" + merchantId.toString().substring(0, 6);

        jdbcClient.sql("""
                INSERT INTO merchants (
                    merchant_id, name, slug, onboarding_source, tenant_status,
                    pricing_tier, trial_screening_limit, trial_ends_at, sso_enforced
                ) VALUES (
                    :merchantId, :name, :slug, :source, :status,
                    :tier, :limit, :trialEndsAt, FALSE
                )
                """)
                .param("merchantId", merchantId)
                .param("name", organizationName.trim())
                .param("slug", uniqueSlug)
                .param("source", OnboardingSource.SELF_SIGNUP.name())
                .param("status", TenantStatus.TRIAL_ACTIVE.name())
                .param("tier", PricingTier.SHOPIFY_STARTER.name())
                .param("limit", trialScreeningLimit)
                .param("trialEndsAt", OffsetDateTime.ofInstant(trialEndsAt, ZoneOffset.UTC))
                .update();

        // Provision safe Suggest-Only default policy config
        MerchantPolicyConfig defaults = MerchantPolicyConfig.safeDefaults(merchantId);
        jdbcClient.sql("""
                INSERT INTO merchant_policy_configs (
                    merchant_id, match_threshold, auto_clear_enabled, shadow_mode_enabled,
                    rfi_enabled, max_rfi_attempts, mandatory_escalation_order_value_usd,
                    auto_clear_max_order_value_usd, pep_screening_enabled
                ) VALUES (
                    :merchantId, :threshold, :autoClear, :shadowMode,
                    :rfiEnabled, :maxRfi, :mandatoryEsc, :autoClearMax, :pep
                )
                """)
                .param("merchantId", merchantId)
                .param("threshold", defaults.matchThreshold())
                .param("autoClear", defaults.autoClearEnabled())
                .param("shadowMode", defaults.shadowModeEnabled())
                .param("rfiEnabled", defaults.rfiEnabled())
                .param("maxRfi", defaults.maxRfiAttempts())
                .param("mandatoryEsc", defaults.mandatoryEscalationOrderValueUsd())
                .param("autoClearMax", defaults.autoClearMaxOrderValueUsd())
                .param("pep", defaults.pepScreeningEnabled())
                .update();

        String normalizedEmail = workEmail.trim().toLowerCase();
        UUID userId = jdbcClient.sql("SELECT user_id FROM users WHERE lower(email) = lower(:email)")
                .param("email", normalizedEmail)
                .query((rs, rowNum) -> rs.getObject("user_id", UUID.class))
                .optional()
                .orElseGet(() -> {
                    UUID newUserId = UUID.randomUUID();
                    jdbcClient.sql("""
                            INSERT INTO users (user_id, email, display_name, email_verified, active)
                            VALUES (:userId, :email, :displayName, FALSE, TRUE)
                            """)
                            .param("userId", newUserId)
                            .param("email", normalizedEmail)
                            .param("displayName", organizationName.trim() + " Admin")
                            .update();
                    return newUserId;
                });

        jdbcClient.sql("""
                INSERT INTO tenant_memberships (user_id, merchant_id, roles)
                VALUES (:userId, :merchantId, ARRAY['TENANT_ADMIN']::text[])
                ON CONFLICT (user_id, merchant_id) DO UPDATE SET roles = ARRAY['TENANT_ADMIN']::text[]
                """)
                .param("userId", userId)
                .param("merchantId", merchantId)
                .update();

        return new SelfSignupProvisionResult(
                merchantId,
                userId,
                organizationName.trim(),
                uniqueSlug,
                trialScreeningLimit,
                trialEndsAt,
                Set.of(TenantRole.TENANT_ADMIN)
        );
    }

    private OidcProviderConfig mapOidcProvider(ResultSet rs, int rowNum) throws SQLException {
        Map<String, TenantRole> roleMap = new HashMap<>();
        String roleMapJson = rs.getString("role_map_json");
        if (roleMapJson != null && !roleMapJson.isBlank()) {
            try {
                Map<String, String> raw = objectMapper.readValue(roleMapJson, new TypeReference<>() {});
                for (Map.Entry<String, String> entry : raw.entrySet()) {
                    roleMap.put(entry.getKey(), TenantRole.valueOf(entry.getValue()));
                }
            } catch (Exception ignored) {
                // Keep empty map on malformed JSON
            }
        }
        return new OidcProviderConfig(
                rs.getObject("provider_id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getString("registration_id"),
                rs.getString("display_name"),
                rs.getString("issuer_uri"),
                rs.getString("client_id"),
                rs.getString("secret_json"),
                rs.getString("group_claim_name"),
                roleMap,
                rs.getBoolean("enabled")
        );
    }

    private static Set<String> readStringSet(ResultSet rs, String col) throws SQLException {
        Array array = rs.getArray(col);
        if (array == null) {
            return Set.of();
        }
        Object raw = array.getArray();
        if (raw instanceof String[] strings) {
            return new LinkedHashSet<>(Arrays.asList(strings));
        }
        return Set.of();
    }
}
