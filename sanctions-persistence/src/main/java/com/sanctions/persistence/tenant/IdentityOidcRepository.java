package com.sanctions.persistence.tenant;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getStringList;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toJson;
import static com.sanctions.persistence.support.PgJdbcSupport.toJsonArray;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.identity.OidcProviderConfig;
import com.sanctions.domain.identity.PlatformRole;
import com.sanctions.domain.identity.TenantRole;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Repository for multi-tenant identity, memberships, dynamic OIDC SSO providers,
 * verified corporate email domains (Home Realm Discovery / shadow-tenant prevention),
 * passwordless magic links, and scoped M2M API keys.
 */
@Repository
public class IdentityOidcRepository {

    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public IdentityOidcRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    // ---- Users ----

    public UserRecord createOrFindUser(String email, String displayName, Set<PlatformRole> platformRoles, boolean emailVerified) {
        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        List<String> roleNames = platformRoles == null
                ? List.of()
                : platformRoles.stream().map(Enum::name).toList();

        return jdbcClient.sql("""
                INSERT INTO users (email, display_name, platform_roles, email_verified)
                VALUES (
                    :email,
                    :displayName,
                    ARRAY(SELECT jsonb_array_elements_text(CAST(:platformRolesJson AS jsonb))),
                    :emailVerified
                )
                ON CONFLICT (email) DO UPDATE SET
                    display_name = COALESCE(EXCLUDED.display_name, users.display_name),
                    email_verified = users.email_verified OR EXCLUDED.email_verified
                RETURNING *
                """)
                .param("email", normalizedEmail)
                .param("displayName", displayName)
                .param("platformRolesJson", toJsonArray(objectMapper, roleNames))
                .param("emailVerified", emailVerified)
                .query(this::mapUserRow)
                .single();
    }

    public Optional<UserRecord> findUserById(UUID userId) {
        return jdbcClient.sql("SELECT * FROM users WHERE user_id = :userId")
                .param("userId", userId)
                .query(this::mapUserRow)
                .optional();
    }

    public Optional<UserRecord> findUserByEmail(String email) {
        return jdbcClient.sql("SELECT * FROM users WHERE lower(email) = lower(:email) LIMIT 1")
                .param("email", email.trim())
                .query(this::mapUserRow)
                .optional();
    }

    public void updateLastLogin(UUID userId) {
        jdbcClient.sql("UPDATE users SET last_login_at = now() WHERE user_id = :userId")
                .param("userId", userId)
                .update();
    }

    // ---- Tenant Memberships ----

    public TenantMembershipRecord upsertMembership(UUID userId, UUID merchantId, Set<TenantRole> roles) {
        List<String> roleNames = roles == null ? List.of() : roles.stream().map(Enum::name).toList();
        return jdbcClient.sql("""
                INSERT INTO tenant_memberships (user_id, merchant_id, roles)
                VALUES (
                    :userId,
                    :merchantId,
                    ARRAY(SELECT jsonb_array_elements_text(CAST(:rolesJson AS jsonb)))
                )
                ON CONFLICT (user_id, merchant_id) DO UPDATE SET
                    roles = EXCLUDED.roles
                RETURNING *
                """)
                .param("userId", userId)
                .param("merchantId", merchantId)
                .param("rolesJson", toJsonArray(objectMapper, roleNames))
                .query(this::mapMembershipRow)
                .single();
    }

    public List<TenantMembershipRecord> findMembershipsByUser(UUID userId) {
        return jdbcClient.sql("""
                SELECT * FROM tenant_memberships
                WHERE user_id = :userId
                ORDER BY created_at ASC
                """)
                .param("userId", userId)
                .query(this::mapMembershipRow)
                .list();
    }

    public Optional<TenantMembershipRecord> findMembership(UUID userId, UUID merchantId) {
        return jdbcClient.sql("""
                SELECT * FROM tenant_memberships
                WHERE user_id = :userId
                  AND merchant_id = :merchantId
                """)
                .param("userId", userId)
                .param("merchantId", merchantId)
                .query(this::mapMembershipRow)
                .optional();
    }

    // ---- Dynamic OIDC Providers ----

    public OidcProviderConfig upsertOidcProvider(OidcProviderConfig config) {
        Objects.requireNonNull(config, "config must not be null");
        UUID providerId = config.providerId() != null ? config.providerId() : UUID.randomUUID();
        Map<String, String> serializedRoleMap = new LinkedHashMap<>();
        config.groupRoleMap().forEach((group, role) -> serializedRoleMap.put(group, role.name()));

        return jdbcClient.sql("""
                INSERT INTO tenant_oidc_providers (
                    provider_id,
                    merchant_id,
                    registration_id,
                    display_name,
                    issuer_uri,
                    client_id,
                    encrypted_client_secret_json,
                    group_claim_name,
                    group_role_map_json,
                    enabled,
                    updated_at
                ) VALUES (
                    :providerId,
                    :merchantId,
                    :registrationId,
                    :displayName,
                    :issuerUri,
                    :clientId,
                    CAST(:encryptedClientSecretJson AS jsonb),
                    :groupClaimName,
                    CAST(:groupRoleMapJson AS jsonb),
                    :enabled,
                    now()
                )
                ON CONFLICT (registration_id) DO UPDATE SET
                    display_name = EXCLUDED.display_name,
                    issuer_uri = EXCLUDED.issuer_uri,
                    client_id = EXCLUDED.client_id,
                    encrypted_client_secret_json = COALESCE(EXCLUDED.encrypted_client_secret_json, tenant_oidc_providers.encrypted_client_secret_json),
                    group_claim_name = EXCLUDED.group_claim_name,
                    group_role_map_json = EXCLUDED.group_role_map_json,
                    enabled = EXCLUDED.enabled,
                    updated_at = now()
                RETURNING *
                """)
                .param("providerId", providerId)
                .param("merchantId", config.merchantId())
                .param("registrationId", config.registrationId())
                .param("displayName", config.displayName())
                .param("issuerUri", config.issuerUri())
                .param("clientId", config.clientId())
                .param("encryptedClientSecretJson", config.encryptedClientSecretJson(), Types.VARCHAR)
                .param("groupClaimName", config.groupClaimName() != null ? config.groupClaimName() : "groups")
                .param("groupRoleMapJson", toJson(objectMapper, serializedRoleMap), Types.VARCHAR)
                .param("enabled", config.enabled())
                .query(this::mapOidcProviderRow)
                .single();
    }

    public Optional<OidcProviderConfig> findOidcProviderByRegistrationId(String registrationId) {
        return jdbcClient.sql("""
                SELECT * FROM tenant_oidc_providers
                WHERE registration_id = :registrationId
                  AND enabled = TRUE
                """)
                .param("registrationId", registrationId)
                .query(this::mapOidcProviderRow)
                .optional();
    }

    public List<OidcProviderConfig> findEnabledOidcProvidersByMerchant(UUID merchantId) {
        return jdbcClient.sql("""
                SELECT * FROM tenant_oidc_providers
                WHERE merchant_id = :merchantId
                  AND enabled = TRUE
                ORDER BY created_at ASC
                """)
                .param("merchantId", merchantId)
                .query(this::mapOidcProviderRow)
                .list();
    }

    public List<OidcProviderConfig> findAllEnabledOidcProviders() {
        return jdbcClient.sql("""
                SELECT * FROM tenant_oidc_providers
                WHERE enabled = TRUE
                ORDER BY created_at ASC
                """)
                .query(this::mapOidcProviderRow)
                .list();
    }

    // ---- Verified Domains (Home Realm Discovery & Self-Signup Collision Check) ----

    public VerifiedDomainRecord createDomain(UUID merchantId, String domain, String verificationToken, boolean verified) {
        String normalizedDomain = domain.trim().toLowerCase(Locale.ROOT);
        return jdbcClient.sql("""
                INSERT INTO tenant_verified_domains (
                    merchant_id,
                    domain,
                    verification_token,
                    verified,
                    verified_at
                ) VALUES (
                    :merchantId,
                    :domain,
                    :verificationToken,
                    :verified,
                    CASE WHEN :verified THEN now() ELSE NULL END
                )
                ON CONFLICT (domain) DO UPDATE SET
                    merchant_id = EXCLUDED.merchant_id,
                    verification_token = EXCLUDED.verification_token,
                    verified = EXCLUDED.verified,
                    verified_at = CASE WHEN EXCLUDED.verified THEN now() ELSE tenant_verified_domains.verified_at END
                RETURNING *
                """)
                .param("merchantId", merchantId)
                .param("domain", normalizedDomain)
                .param("verificationToken", verificationToken)
                .param("verified", verified)
                .query(this::mapVerifiedDomainRow)
                .single();
    }

    public boolean markDomainVerified(UUID merchantId, String domain) {
        int updated = jdbcClient.sql("""
                UPDATE tenant_verified_domains
                SET verified = TRUE,
                    verified_at = now()
                WHERE merchant_id = :merchantId
                  AND lower(domain) = lower(:domain)
                """)
                .param("merchantId", merchantId)
                .param("domain", domain.trim())
                .update();
        return updated > 0;
    }

    public Optional<VerifiedDomainRecord> findVerifiedDomain(String domain) {
        return jdbcClient.sql("""
                SELECT * FROM tenant_verified_domains
                WHERE lower(domain) = lower(:domain)
                  AND verified = TRUE
                LIMIT 1
                """)
                .param("domain", domain.trim())
                .query(this::mapVerifiedDomainRow)
                .optional();
    }

    public List<VerifiedDomainRecord> findDomainsByMerchant(UUID merchantId) {
        return jdbcClient.sql("""
                SELECT * FROM tenant_verified_domains
                WHERE merchant_id = :merchantId
                ORDER BY created_at ASC
                """)
                .param("merchantId", merchantId)
                .query(this::mapVerifiedDomainRow)
                .list();
    }

    // ---- Passwordless Magic Links ----

    public MagicLinkRecord createMagicLink(
            String email,
            UUID merchantId,
            String tokenSha256,
            String purpose,
            Instant expiresAt
    ) {
        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        return jdbcClient.sql("""
                INSERT INTO auth_magic_links (
                    email,
                    merchant_id,
                    token_sha256,
                    purpose,
                    expires_at
                ) VALUES (
                    :email,
                    :merchantId,
                    :tokenSha256,
                    :purpose,
                    :expiresAt
                )
                RETURNING *
                """)
                .param("email", normalizedEmail)
                .param("merchantId", merchantId)
                .param("tokenSha256", tokenSha256)
                .param("purpose", purpose != null ? purpose : "LOGIN")
                .param("expiresAt", toOffsetDateTime(expiresAt))
                .query(this::mapMagicLinkRow)
                .single();
    }

    /**
     * Atomically consumes a single-use unexpired magic link token.
     */
    public Optional<MagicLinkRecord> consumeMagicLink(String tokenSha256) {
        return jdbcClient.sql("""
                UPDATE auth_magic_links
                SET consumed_at = now()
                WHERE token_sha256 = :tokenSha256
                  AND consumed_at IS NULL
                  AND expires_at > now()
                RETURNING *
                """)
                .param("tokenSha256", tokenSha256)
                .query(this::mapMagicLinkRow)
                .optional();
    }

    // ---- Scoped Tenant API Keys ----

    public ApiKeyRecord createApiKey(
            UUID merchantId,
            String name,
            String keyPrefix,
            String keySha256,
            Set<String> scopes,
            UUID createdByUserId,
            Instant expiresAt
    ) {
        return jdbcClient.sql("""
                INSERT INTO tenant_api_keys (
                    merchant_id,
                    name,
                    key_prefix,
                    key_sha256,
                    scopes,
                    created_by_user_id,
                    expires_at
                ) VALUES (
                    :merchantId,
                    :name,
                    :keyPrefix,
                    :keySha256,
                    ARRAY(SELECT jsonb_array_elements_text(CAST(:scopesJson AS jsonb))),
                    :createdByUserId,
                    :expiresAt
                )
                RETURNING *
                """)
                .param("merchantId", merchantId)
                .param("name", name)
                .param("keyPrefix", keyPrefix)
                .param("keySha256", keySha256)
                .param("scopesJson", toJsonArray(objectMapper, scopes))
                .param("createdByUserId", createdByUserId)
                .param("expiresAt", toOffsetDateTime(expiresAt))
                .query(this::mapApiKeyRow)
                .single();
    }

    public Optional<ApiKeyRecord> findActiveApiKeyByHash(String keySha256) {
        return jdbcClient.sql("""
                SELECT * FROM tenant_api_keys
                WHERE key_sha256 = :keySha256
                  AND revoked_at IS NULL
                  AND (expires_at IS NULL OR expires_at > now())
                LIMIT 1
                """)
                .param("keySha256", keySha256)
                .query(this::mapApiKeyRow)
                .optional();
    }

    public void touchApiKeyLastUsed(UUID apiKeyId) {
        jdbcClient.sql("UPDATE tenant_api_keys SET last_used_at = now() WHERE api_key_id = :apiKeyId")
                .param("apiKeyId", apiKeyId)
                .update();
    }

    public boolean revokeApiKey(UUID merchantId, UUID apiKeyId) {
        int updated = jdbcClient.sql("""
                UPDATE tenant_api_keys
                SET revoked_at = now()
                WHERE merchant_id = :merchantId
                  AND api_key_id = :apiKeyId
                  AND revoked_at IS NULL
                """)
                .param("merchantId", merchantId)
                .param("apiKeyId", apiKeyId)
                .update();
        return updated > 0;
    }

    public List<ApiKeyRecord> findApiKeysByMerchant(UUID merchantId) {
        return jdbcClient.sql("""
                SELECT * FROM tenant_api_keys
                WHERE merchant_id = :merchantId
                ORDER BY created_at DESC
                """)
                .param("merchantId", merchantId)
                .query(this::mapApiKeyRow)
                .list();
    }

    // ---- Row Mappers ----

    private UserRecord mapUserRow(ResultSet rs, int rowNum) throws SQLException {
        Set<PlatformRole> roles = getStringList(rs, "platform_roles").stream()
                .map(PlatformRole::valueOf)
                .collect(Collectors.toUnmodifiableSet());
        return new UserRecord(
                getUuid(rs, "user_id"),
                rs.getString("email"),
                rs.getString("display_name"),
                roles,
                rs.getBoolean("email_verified"),
                rs.getBoolean("active"),
                getInstant(rs, "created_at"),
                getInstant(rs, "last_login_at")
        );
    }

    private TenantMembershipRecord mapMembershipRow(ResultSet rs, int rowNum) throws SQLException {
        Set<TenantRole> roles = getStringList(rs, "roles").stream()
                .map(TenantRole::valueOf)
                .collect(Collectors.toUnmodifiableSet());
        return new TenantMembershipRecord(
                getUuid(rs, "membership_id"),
                getUuid(rs, "user_id"),
                getUuid(rs, "merchant_id"),
                roles,
                getInstant(rs, "created_at")
        );
    }

    private OidcProviderConfig mapOidcProviderRow(ResultSet rs, int rowNum) throws SQLException {
        Map<String, TenantRole> roleMap = new LinkedHashMap<>();
        String rawJson = rs.getString("group_role_map_json");
        if (rawJson != null && !rawJson.isBlank()) {
            try {
                Map<String, String> parsed = objectMapper.readValue(rawJson, STRING_MAP_TYPE);
                parsed.forEach((group, role) -> roleMap.put(group, TenantRole.valueOf(role)));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to deserialize group_role_map_json", e);
            }
        }
        return new OidcProviderConfig(
                getUuid(rs, "provider_id"),
                getUuid(rs, "merchant_id"),
                rs.getString("registration_id"),
                rs.getString("display_name"),
                rs.getString("issuer_uri"),
                rs.getString("client_id"),
                rs.getString("encrypted_client_secret_json"),
                rs.getString("group_claim_name"),
                roleMap,
                rs.getBoolean("enabled")
        );
    }

    private VerifiedDomainRecord mapVerifiedDomainRow(ResultSet rs, int rowNum) throws SQLException {
        return new VerifiedDomainRecord(
                getUuid(rs, "domain_id"),
                getUuid(rs, "merchant_id"),
                rs.getString("domain"),
                rs.getString("verification_token"),
                rs.getBoolean("verified"),
                getInstant(rs, "verified_at"),
                getInstant(rs, "created_at")
        );
    }

    private MagicLinkRecord mapMagicLinkRow(ResultSet rs, int rowNum) throws SQLException {
        return new MagicLinkRecord(
                getUuid(rs, "token_id"),
                rs.getString("email"),
                getUuid(rs, "merchant_id"),
                rs.getString("token_sha256"),
                rs.getString("purpose"),
                getInstant(rs, "expires_at"),
                getInstant(rs, "consumed_at"),
                getInstant(rs, "created_at")
        );
    }

    private ApiKeyRecord mapApiKeyRow(ResultSet rs, int rowNum) throws SQLException {
        return new ApiKeyRecord(
                getUuid(rs, "api_key_id"),
                getUuid(rs, "merchant_id"),
                rs.getString("name"),
                rs.getString("key_prefix"),
                rs.getString("key_sha256"),
                Set.copyOf(getStringList(rs, "scopes")),
                getUuid(rs, "created_by_user_id"),
                getInstant(rs, "last_used_at"),
                getInstant(rs, "revoked_at"),
                getInstant(rs, "expires_at"),
                getInstant(rs, "created_at")
        );
    }

    // ---- Records ----

    public record UserRecord(
            UUID userId,
            String email,
            String displayName,
            Set<PlatformRole> platformRoles,
            boolean emailVerified,
            boolean active,
            Instant createdAt,
            Instant lastLoginAt
    ) {}

    public record TenantMembershipRecord(
            UUID membershipId,
            UUID userId,
            UUID merchantId,
            Set<TenantRole> roles,
            Instant createdAt
    ) {}

    public record VerifiedDomainRecord(
            UUID domainId,
            UUID merchantId,
            String domain,
            String verificationToken,
            boolean verified,
            Instant verifiedAt,
            Instant createdAt
    ) {}

    public record MagicLinkRecord(
            UUID tokenId,
            String email,
            UUID merchantId,
            String tokenSha256,
            String purpose,
            Instant expiresAt,
            Instant consumedAt,
            Instant createdAt
    ) {}

    public record ApiKeyRecord(
            UUID apiKeyId,
            UUID merchantId,
            String name,
            String keyPrefix,
            String keySha256,
            Set<String> scopes,
            UUID createdByUserId,
            Instant lastUsedAt,
            Instant revokedAt,
            Instant expiresAt,
            Instant createdAt
    ) {}
}
