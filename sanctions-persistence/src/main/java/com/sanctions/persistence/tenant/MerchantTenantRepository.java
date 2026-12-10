package com.sanctions.persistence.tenant;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getStringList;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toJsonArray;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.billing.PricingTier;
import com.sanctions.domain.identity.MerchantTenant;
import com.sanctions.domain.identity.OnboardingSource;
import com.sanctions.domain.identity.TenantStatus;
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
 * Repository for {@code merchants} and {@code connector_installations}.
 */
@Repository
public class MerchantTenantRepository {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public MerchantTenantRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public MerchantTenant create(MerchantTenant tenant) {
        Objects.requireNonNull(tenant, "tenant must not be null");
        UUID merchantId = tenant.merchantId() != null ? tenant.merchantId() : UUID.randomUUID();
        Instant createdAt = tenant.createdAt() != null ? tenant.createdAt() : Instant.now();

        return jdbcClient.sql("""
                INSERT INTO merchants (
                    merchant_id,
                    name,
                    slug,
                    onboarding_source,
                    tenant_status,
                    pricing_tier,
                    trial_screening_limit,
                    trial_ends_at,
                    sso_enforced,
                    created_at,
                    updated_at
                ) VALUES (
                    :merchantId,
                    :name,
                    :slug,
                    :onboardingSource,
                    :tenantStatus,
                    :pricingTier,
                    :trialScreeningLimit,
                    :trialEndsAt,
                    :ssoEnforced,
                    :createdAt,
                    :createdAt
                )
                RETURNING *
                """)
                .param("merchantId", merchantId)
                .param("name", tenant.name())
                .param("slug", tenant.slug())
                .param("onboardingSource", tenant.onboardingSource().name())
                .param("tenantStatus", tenant.status().name())
                .param("pricingTier", tenant.pricingTier().name())
                .param("trialScreeningLimit", tenant.trialScreeningLimit())
                .param("trialEndsAt", toOffsetDateTime(tenant.trialEndsAt()))
                .param("ssoEnforced", tenant.ssoEnforced())
                .param("createdAt", toOffsetDateTime(createdAt))
                .query(this::mapMerchantRow)
                .single();
    }

    public Optional<MerchantTenant> findById(UUID merchantId) {
        return jdbcClient.sql("SELECT * FROM merchants WHERE merchant_id = :merchantId")
                .param("merchantId", merchantId)
                .query(this::mapMerchantRow)
                .optional();
    }

    public Optional<MerchantTenant> findBySlug(String slug) {
        return jdbcClient.sql("SELECT * FROM merchants WHERE lower(slug) = lower(:slug)")
                .param("slug", slug)
                .query(this::mapMerchantRow)
                .optional();
    }

    public List<MerchantTenant> findAll(int limit, int offset) {
        return jdbcClient.sql("""
                SELECT * FROM merchants
                ORDER BY created_at DESC
                LIMIT :limit OFFSET :offset
                """)
                .param("limit", limit)
                .param("offset", offset)
                .query(this::mapMerchantRow)
                .list();
    }

    public boolean updateStatus(UUID merchantId, TenantStatus status) {
        int updated = jdbcClient.sql("""
                UPDATE merchants
                SET tenant_status = :status,
                    updated_at = now()
                WHERE merchant_id = :merchantId
                """)
                .param("merchantId", merchantId)
                .param("status", status.name())
                .update();
        return updated > 0;
    }

    public boolean updateSsoEnforced(UUID merchantId, boolean ssoEnforced) {
        int updated = jdbcClient.sql("""
                UPDATE merchants
                SET sso_enforced = :ssoEnforced,
                    updated_at = now()
                WHERE merchant_id = :merchantId
                """)
                .param("merchantId", merchantId)
                .param("ssoEnforced", ssoEnforced)
                .update();
        return updated > 0;
    }

    public boolean updatePricingTier(UUID merchantId, PricingTier pricingTier) {
        int updated = jdbcClient.sql("""
                UPDATE merchants
                SET pricing_tier = :pricingTier,
                    updated_at = now()
                WHERE merchant_id = :merchantId
                """)
                .param("merchantId", merchantId)
                .param("pricingTier", pricingTier.name())
                .update();
        return updated > 0;
    }

    public ConnectorInstallationRecord upsertConnectorInstallation(
            UUID merchantId,
            ConnectorType connectorType,
            String externalShopDomain,
            String encryptedCredentialsJson,
            String webhookSecretJson,
            List<String> scopes
    ) {
        return jdbcClient.sql("""
                INSERT INTO connector_installations (
                    merchant_id,
                    connector_type,
                    external_shop_domain,
                    encrypted_credentials_json,
                    webhook_secret_json,
                    scopes,
                    status,
                    installed_at,
                    uninstalled_at
                ) VALUES (
                    :merchantId,
                    :connectorType,
                    :externalShopDomain,
                    CAST(:encryptedCredentialsJson AS jsonb),
                    CAST(:webhookSecretJson AS jsonb),
                    ARRAY(SELECT jsonb_array_elements_text(CAST(:scopesJson AS jsonb))),
                    'ACTIVE',
                    now(),
                    NULL
                )
                ON CONFLICT (connector_type, external_shop_domain) DO UPDATE SET
                    merchant_id = EXCLUDED.merchant_id,
                    encrypted_credentials_json = EXCLUDED.encrypted_credentials_json,
                    webhook_secret_json = EXCLUDED.webhook_secret_json,
                    scopes = EXCLUDED.scopes,
                    status = 'ACTIVE',
                    uninstalled_at = NULL
                RETURNING *
                """)
                .param("merchantId", merchantId)
                .param("connectorType", connectorType.name())
                .param("externalShopDomain", externalShopDomain)
                .param("encryptedCredentialsJson", encryptedCredentialsJson, Types.VARCHAR)
                .param("webhookSecretJson", webhookSecretJson, Types.VARCHAR)
                .param("scopesJson", toJsonArray(objectMapper, scopes), Types.VARCHAR)
                .query(this::mapConnectorRow)
                .single();
    }

    public Optional<ConnectorInstallationRecord> findConnectorInstallation(
            ConnectorType connectorType,
            String externalShopDomain
    ) {
        return jdbcClient.sql("""
                SELECT * FROM connector_installations
                WHERE connector_type = :connectorType
                  AND lower(external_shop_domain) = lower(:externalShopDomain)
                LIMIT 1
                """)
                .param("connectorType", connectorType.name())
                .param("externalShopDomain", externalShopDomain)
                .query(this::mapConnectorRow)
                .optional();
    }

    public List<ConnectorInstallationRecord> findInstallationsByMerchant(UUID merchantId) {
        return jdbcClient.sql("""
                SELECT * FROM connector_installations
                WHERE merchant_id = :merchantId
                ORDER BY installed_at DESC
                """)
                .param("merchantId", merchantId)
                .query(this::mapConnectorRow)
                .list();
    }

    public boolean markConnectorUninstalled(ConnectorType connectorType, String externalShopDomain) {
        int updated = jdbcClient.sql("""
                UPDATE connector_installations
                SET status = 'DISCONNECTED',
                    encrypted_credentials_json = NULL,
                    uninstalled_at = now()
                WHERE connector_type = :connectorType
                  AND lower(external_shop_domain) = lower(:externalShopDomain)
                """)
                .param("connectorType", connectorType.name())
                .param("externalShopDomain", externalShopDomain)
                .update();
        return updated > 0;
    }

    private MerchantTenant mapMerchantRow(ResultSet rs, int rowNum) throws SQLException {
        return new MerchantTenant(
                getUuid(rs, "merchant_id"),
                rs.getString("name"),
                rs.getString("slug"),
                OnboardingSource.valueOf(rs.getString("onboarding_source")),
                TenantStatus.valueOf(rs.getString("tenant_status")),
                PricingTier.valueOf(rs.getString("pricing_tier")),
                rs.getInt("trial_screening_limit"),
                getInstant(rs, "trial_ends_at"),
                rs.getBoolean("sso_enforced"),
                getInstant(rs, "created_at")
        );
    }

    private ConnectorInstallationRecord mapConnectorRow(ResultSet rs, int rowNum) throws SQLException {
        return new ConnectorInstallationRecord(
                getUuid(rs, "installation_id"),
                getUuid(rs, "merchant_id"),
                ConnectorType.valueOf(rs.getString("connector_type")),
                rs.getString("external_shop_domain"),
                rs.getString("encrypted_credentials_json"),
                rs.getString("webhook_secret_json"),
                getStringList(rs, "scopes"),
                rs.getString("status"),
                getInstant(rs, "installed_at"),
                getInstant(rs, "uninstalled_at")
        );
    }

    public record ConnectorInstallationRecord(
            UUID installationId,
            UUID merchantId,
            ConnectorType connectorType,
            String externalShopDomain,
            String encryptedCredentialsJson,
            String webhookSecretJson,
            List<String> scopes,
            String status,
            Instant installedAt,
            Instant uninstalledAt
    ) {
        public ConnectorInstallationRecord {
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
        }
    }
}
