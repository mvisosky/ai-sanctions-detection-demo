package com.sanctions.persistence.tenant;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toOffsetDateTime;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.billing.PricingTier;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Repository for {@code billing_subscriptions} and idempotent {@code usage_meter_events}
 * keyed by {@code UNIQUE (merchant_id, screening_event_id)}.
 */
@Repository
public class BillingMeterRepository {

    private final JdbcClient jdbcClient;

    public BillingMeterRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    /**
     * Records a billable screening event idempotently.
     *
     * @return {@code true} if the usage event was newly inserted, {@code false} if already metered.
     */
    public boolean recordUsageIdempotent(
            UUID merchantId,
            UUID screeningEventId,
            ConnectorType connectorType,
            int billableUnits
    ) {
        int inserted = jdbcClient.sql("""
                INSERT INTO usage_meter_events (
                    merchant_id,
                    screening_event_id,
                    connector_type,
                    billable_units
                ) VALUES (
                    :merchantId,
                    :screeningEventId,
                    :connectorType,
                    :billableUnits
                )
                ON CONFLICT (merchant_id, screening_event_id) DO NOTHING
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .param("connectorType", connectorType.name())
                .param("billableUnits", Math.max(1, billableUnits))
                .update();
        return inserted > 0;
    }

    public void markUsageReported(UUID merchantId, UUID screeningEventId, String externalUsageRecordId) {
        jdbcClient.sql("""
                UPDATE usage_meter_events
                SET external_usage_record_id = :externalUsageRecordId,
                    reported_to_billing_at = now()
                WHERE merchant_id = :merchantId
                  AND screening_event_id = :screeningEventId
                """)
                .param("merchantId", merchantId)
                .param("screeningEventId", screeningEventId)
                .param("externalUsageRecordId", externalUsageRecordId)
                .update();
    }

    public long countUsageInPeriod(UUID merchantId, Instant fromInclusive, Instant toExclusive) {
        Long total = jdbcClient.sql("""
                SELECT COALESCE(SUM(billable_units), 0)
                FROM usage_meter_events
                WHERE merchant_id = :merchantId
                  AND created_at >= :fromInclusive
                  AND created_at < :toExclusive
                """)
                .param("merchantId", merchantId)
                .param("fromInclusive", toOffsetDateTime(fromInclusive))
                .param("toExclusive", toOffsetDateTime(toExclusive))
                .query(Long.class)
                .single();
        return total == null ? 0L : total;
    }

    public long countTotalUsage(UUID merchantId) {
        Long total = jdbcClient.sql("""
                SELECT COALESCE(SUM(billable_units), 0)
                FROM usage_meter_events
                WHERE merchant_id = :merchantId
                """)
                .param("merchantId", merchantId)
                .query(Long.class)
                .single();
        return total == null ? 0L : total;
    }

    public BillingSubscriptionRecord upsertSubscription(BillingSubscriptionRecord subscription) {
        Objects.requireNonNull(subscription, "subscription must not be null");
        UUID subId = subscription.subscriptionId() != null ? subscription.subscriptionId() : UUID.randomUUID();
        return jdbcClient.sql("""
                INSERT INTO billing_subscriptions (
                    subscription_id,
                    merchant_id,
                    billing_provider,
                    external_subscription_id,
                    pricing_tier,
                    status,
                    current_period_start,
                    current_period_end,
                    included_screenings,
                    overage_unit_price_usd,
                    updated_at
                ) VALUES (
                    :subscriptionId,
                    :merchantId,
                    :billingProvider,
                    :externalSubscriptionId,
                    :pricingTier,
                    :status,
                    :currentPeriodStart,
                    :currentPeriodEnd,
                    :includedScreenings,
                    :overageUnitPriceUsd,
                    now()
                )
                ON CONFLICT (subscription_id) DO UPDATE SET
                    external_subscription_id = EXCLUDED.external_subscription_id,
                    pricing_tier = EXCLUDED.pricing_tier,
                    status = EXCLUDED.status,
                    current_period_start = EXCLUDED.current_period_start,
                    current_period_end = EXCLUDED.current_period_end,
                    included_screenings = EXCLUDED.included_screenings,
                    overage_unit_price_usd = EXCLUDED.overage_unit_price_usd,
                    updated_at = now()
                RETURNING *
                """)
                .param("subscriptionId", subId)
                .param("merchantId", subscription.merchantId())
                .param("billingProvider", subscription.billingProvider())
                .param("externalSubscriptionId", subscription.externalSubscriptionId())
                .param("pricingTier", subscription.pricingTier().name())
                .param("status", subscription.status())
                .param("currentPeriodStart", toOffsetDateTime(subscription.currentPeriodStart()))
                .param("currentPeriodEnd", toOffsetDateTime(subscription.currentPeriodEnd()))
                .param("includedScreenings", subscription.includedScreenings())
                .param("overageUnitPriceUsd", subscription.overageUnitPriceUsd())
                .query(this::mapSubscriptionRow)
                .single();
    }

    public Optional<BillingSubscriptionRecord> findActiveSubscription(UUID merchantId) {
        return jdbcClient.sql("""
                SELECT * FROM billing_subscriptions
                WHERE merchant_id = :merchantId
                  AND status IN ('TRIALING', 'ACTIVE')
                ORDER BY created_at DESC
                LIMIT 1
                """)
                .param("merchantId", merchantId)
                .query(this::mapSubscriptionRow)
                .optional();
    }

    private BillingSubscriptionRecord mapSubscriptionRow(ResultSet rs, int rowNum) throws SQLException {
        return new BillingSubscriptionRecord(
                getUuid(rs, "subscription_id"),
                getUuid(rs, "merchant_id"),
                rs.getString("billing_provider"),
                rs.getString("external_subscription_id"),
                PricingTier.valueOf(rs.getString("pricing_tier")),
                rs.getString("status"),
                getInstant(rs, "current_period_start"),
                getInstant(rs, "current_period_end"),
                rs.getInt("included_screenings"),
                rs.getBigDecimal("overage_unit_price_usd"),
                getInstant(rs, "created_at")
        );
    }

    public record BillingSubscriptionRecord(
            UUID subscriptionId,
            UUID merchantId,
            String billingProvider,
            String externalSubscriptionId,
            PricingTier pricingTier,
            String status,
            Instant currentPeriodStart,
            Instant currentPeriodEnd,
            int includedScreenings,
            BigDecimal overageUnitPriceUsd,
            Instant createdAt
    ) {}
}
