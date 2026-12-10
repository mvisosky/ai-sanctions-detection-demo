package com.sanctions.persistence.tenant;

import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Repository for per-merchant compliance guardrails ({@code merchant_policy_configs}).
 * Defaults to Suggest-Only ({@link MerchantPolicyConfig#safeDefaults(UUID)}) when unconfigured.
 */
@Repository
public class MerchantPolicyRepository {

    private final JdbcClient jdbcClient;

    public MerchantPolicyRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public MerchantPolicyConfig findOrDefault(UUID merchantId) {
        return findByMerchantId(merchantId).orElseGet(() -> MerchantPolicyConfig.safeDefaults(merchantId));
    }

    public Optional<MerchantPolicyConfig> findByMerchantId(UUID merchantId) {
        return jdbcClient.sql("SELECT * FROM merchant_policy_configs WHERE merchant_id = :merchantId")
                .param("merchantId", merchantId)
                .query(this::mapRow)
                .optional();
    }

    public MerchantPolicyConfig upsert(MerchantPolicyConfig config) {
        Objects.requireNonNull(config, "config must not be null");
        return jdbcClient.sql("""
                INSERT INTO merchant_policy_configs (
                    merchant_id,
                    match_threshold,
                    auto_clear_enabled,
                    shadow_mode_enabled,
                    rfi_enabled,
                    max_rfi_attempts,
                    mandatory_escalation_order_value_usd,
                    auto_clear_max_order_value_usd,
                    pep_screening_enabled,
                    updated_at
                ) VALUES (
                    :merchantId,
                    :matchThreshold,
                    :autoClearEnabled,
                    :shadowModeEnabled,
                    :rfiEnabled,
                    :maxRfiAttempts,
                    :mandatoryEscalationOrderValueUsd,
                    :autoClearMaxOrderValueUsd,
                    :pepScreeningEnabled,
                    now()
                )
                ON CONFLICT (merchant_id) DO UPDATE SET
                    match_threshold = EXCLUDED.match_threshold,
                    auto_clear_enabled = EXCLUDED.auto_clear_enabled,
                    shadow_mode_enabled = EXCLUDED.shadow_mode_enabled,
                    rfi_enabled = EXCLUDED.rfi_enabled,
                    max_rfi_attempts = EXCLUDED.max_rfi_attempts,
                    mandatory_escalation_order_value_usd = EXCLUDED.mandatory_escalation_order_value_usd,
                    auto_clear_max_order_value_usd = EXCLUDED.auto_clear_max_order_value_usd,
                    pep_screening_enabled = EXCLUDED.pep_screening_enabled,
                    updated_at = now()
                RETURNING *
                """)
                .param("merchantId", config.merchantId())
                .param("matchThreshold", config.matchThreshold())
                .param("autoClearEnabled", config.autoClearEnabled())
                .param("shadowModeEnabled", config.shadowModeEnabled())
                .param("rfiEnabled", config.rfiEnabled())
                .param("maxRfiAttempts", config.maxRfiAttempts())
                .param("mandatoryEscalationOrderValueUsd", config.mandatoryEscalationOrderValueUsd())
                .param("autoClearMaxOrderValueUsd", config.autoClearMaxOrderValueUsd())
                .param("pepScreeningEnabled", config.pepScreeningEnabled())
                .query(this::mapRow)
                .single();
    }

    private MerchantPolicyConfig mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new MerchantPolicyConfig(
                getUuid(rs, "merchant_id"),
                rs.getDouble("match_threshold"),
                rs.getBoolean("auto_clear_enabled"),
                rs.getBoolean("shadow_mode_enabled"),
                rs.getBoolean("rfi_enabled"),
                rs.getInt("max_rfi_attempts"),
                rs.getBigDecimal("mandatory_escalation_order_value_usd"),
                rs.getBigDecimal("auto_clear_max_order_value_usd"),
                rs.getBoolean("pep_screening_enabled")
        );
    }
}
