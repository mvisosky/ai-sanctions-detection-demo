package com.sanctions.connector.shopify;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.connector.shopify.ShopifyGdprService.GdprComplianceReport;
import com.sanctions.connector.shopify.ShopifyGdprService.OperationalDataPurgeHandler;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ShopifyGdprServiceTest {

    @Test
    void purgesOperationalDataWhilePreservingOfacAuditTables() {
        AtomicInteger customerPurges = new AtomicInteger();
        AtomicInteger shopPurges = new AtomicInteger();

        ShopifyGdprService service = new ShopifyGdprService(new OperationalDataPurgeHandler() {
            @Override
            public int exportCustomerOperationalRecords(UUID merchantId, String customerId, String email) {
                return 2;
            }

            @Override
            public int purgeCustomerOperationalData(UUID merchantId, String customerId, String email) {
                customerPurges.incrementAndGet();
                return 3;
            }

            @Override
            public int purgeShopOperationalData(UUID merchantId, String shopDomain) {
                shopPurges.incrementAndGet();
                return 14;
            }
        });

        UUID merchantId = UUID.randomUUID();
        GdprComplianceReport dataReq = service.handleCustomerDataRequest(merchantId, "demo.myshopify.com", "cust-1", "a@b.com");
        GdprComplianceReport custRedact = service.handleCustomerRedact(merchantId, "demo.myshopify.com", "cust-1", "a@b.com");
        GdprComplianceReport shopRedact = service.handleShopRedact(merchantId, "demo.myshopify.com");

        assertThat(dataReq.operationalRecordsAffected()).isEqualTo(2);
        assertThat(custRedact.operationalRecordsAffected()).isEqualTo(3);
        assertThat(shopRedact.operationalRecordsAffected()).isEqualTo(14);
        assertThat(customerPurges.get()).isEqualTo(1);
        assertThat(shopPurges.get()).isEqualTo(1);

        assertThat(custRedact.preservedImmutableAuditTables())
                .containsExactly("screening_events", "triage_agent_runs", "case_dispositions");
        assertThat(custRedact.legalRetentionBasis())
                .contains("31 CFR § 501.601")
                .contains("GDPR Art. 17(3)(b)");
        assertThat(shopRedact.preservedImmutableAuditTables())
                .containsExactly("screening_events", "triage_agent_runs", "case_dispositions");
    }
}
