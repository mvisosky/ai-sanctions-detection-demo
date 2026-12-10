package com.sanctions.connector.shopify;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Handles Shopify mandatory GDPR / privacy compliance webhooks:
 * <ul>
 *   <li>{@code customers/data_request}</li>
 *   <li>{@code customers/redact}</li>
 *   <li>{@code shop/redact}</li>
 * </ul>
 * Purges mutable operational state while explicitly documenting and preserving immutable compliance
 * audit records under the OFAC 10-year recordkeeping legal obligation (31 CFR § 501.601) and
 * GDPR Article 17(3)(b) erasure exemption.
 */
public class ShopifyGdprService {

    public static final String LEGAL_RETENTION_BASIS =
            "OFAC 10-Year Recordkeeping Mandate (31 CFR § 501.601, effective March 12, 2025) "
                    + "and GDPR Art. 17(3)(b) statutory compliance exception";

    public static final List<String> PRESERVED_IMMUTABLE_AUDIT_TABLES = List.of(
            "screening_events",
            "triage_agent_runs",
            "case_dispositions"
    );

    private final OperationalDataPurgeHandler purgeHandler;

    public ShopifyGdprService() {
        this(OperationalDataPurgeHandler.NOOP);
    }

    public ShopifyGdprService(OperationalDataPurgeHandler purgeHandler) {
        this.purgeHandler = purgeHandler == null ? OperationalDataPurgeHandler.NOOP : purgeHandler;
    }

    public GdprComplianceReport handleCustomerDataRequest(UUID merchantId,
                                                          String shopDomain,
                                                          String customerId,
                                                          String customerEmail) {
        int operationalRecordsExported = purgeHandler.exportCustomerOperationalRecords(merchantId, customerId, customerEmail);
        return new GdprComplianceReport(
                "customers/data_request",
                merchantId,
                shopDomain,
                customerId,
                operationalRecordsExported,
                List.of("alert_work_queue", "merchant_customer_whitelist", "rfi_requests"),
                PRESERVED_IMMUTABLE_AUDIT_TABLES,
                LEGAL_RETENTION_BASIS,
                Instant.now()
        );
    }

    public GdprComplianceReport handleCustomerRedact(UUID merchantId,
                                                     String shopDomain,
                                                     String customerId,
                                                     String customerEmail) {
        int purged = purgeHandler.purgeCustomerOperationalData(merchantId, customerId, customerEmail);
        return new GdprComplianceReport(
                "customers/redact",
                merchantId,
                shopDomain,
                customerId,
                purged,
                List.of("alert_work_queue", "merchant_customer_whitelist", "rfi_requests"),
                PRESERVED_IMMUTABLE_AUDIT_TABLES,
                LEGAL_RETENTION_BASIS,
                Instant.now()
        );
    }

    public GdprComplianceReport handleShopRedact(UUID merchantId, String shopDomain) {
        int purged = purgeHandler.purgeShopOperationalData(merchantId, shopDomain);
        return new GdprComplianceReport(
                "shop/redact",
                merchantId,
                shopDomain,
                null,
                purged,
                List.of("connector_installations", "alert_work_queue", "merchant_customer_whitelist",
                        "rfi_requests", "webhook_outbox"),
                PRESERVED_IMMUTABLE_AUDIT_TABLES,
                LEGAL_RETENTION_BASIS,
                Instant.now()
        );
    }

    public interface OperationalDataPurgeHandler {
        OperationalDataPurgeHandler NOOP = new OperationalDataPurgeHandler() {
            @Override
            public int exportCustomerOperationalRecords(UUID merchantId, String customerId, String email) {
                return 0;
            }

            @Override
            public int purgeCustomerOperationalData(UUID merchantId, String customerId, String email) {
                return 0;
            }

            @Override
            public int purgeShopOperationalData(UUID merchantId, String shopDomain) {
                return 0;
            }
        };

        int exportCustomerOperationalRecords(UUID merchantId, String customerId, String email);
        int purgeCustomerOperationalData(UUID merchantId, String customerId, String email);
        int purgeShopOperationalData(UUID merchantId, String shopDomain);
    }

    public record GdprComplianceReport(
            String topic,
            UUID merchantId,
            String shopDomain,
            String customerId,
            int operationalRecordsAffected,
            List<String> operationalTablesProcessed,
            List<String> preservedImmutableAuditTables,
            String legalRetentionBasis,
            Instant processedAt
    ) {}
}
