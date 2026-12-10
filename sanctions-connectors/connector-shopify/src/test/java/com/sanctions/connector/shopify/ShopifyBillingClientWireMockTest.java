package com.sanctions.connector.shopify;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.sanctions.connector.shopify.ShopifyBillingClient.SubscriptionCreateResult;
import com.sanctions.connector.shopify.ShopifyBillingClient.UsageRecordResult;
import com.sanctions.connector.shopify.ShopifyCredentialsProvider.ShopifyShopCredentials;
import com.sanctions.domain.billing.PricingTier;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class ShopifyBillingClientWireMockTest {

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private static final UUID MERCHANT_ID = UUID.randomUUID();
    private ShopifyBillingClient billingClient;

    @BeforeEach
    void setUp() {
        ShopifyCredentialsProvider credsProvider = id -> Optional.of(new ShopifyShopCredentials(
                MERCHANT_ID, "growth-shop.myshopify.com", "shpat_billing_token", wireMock.baseUrl()));
        ShopifyGraphQlClient graphQlClient = new ShopifyGraphQlClient(
                RestClient.builder()
                        .requestFactory(new JdkClientHttpRequestFactory(
                                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()))
                        .build(),
                new ObjectMapper(), "2025-01", 2, d -> {});
        billingClient = new ShopifyBillingClient(credsProvider, graphQlClient);
    }

    @Test
    void createsSubscriptionWithTierPricingAndSevenDayTrial() {
        wireMock.stubFor(post(urlEqualTo("/admin/api/2025-01/graphql.json"))
                .withRequestBody(containing("appSubscriptionCreate"))
                .withRequestBody(containing("79.00"))
                .withRequestBody(containing("\"trialDays\":7"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": {
                                    "appSubscriptionCreate": {
                                      "confirmationUrl": "https://growth-shop.myshopify.com/admin/charges/confirm/123",
                                      "appSubscription": {
                                        "id": "gid://shopify/AppSubscription/456",
                                        "status": "PENDING",
                                        "lineItems": [
                                          {"id": "gid://shopify/AppSubscriptionLineItem/1", "plan": {"pricingDetails": {"__typename": "AppRecurringPricing"}}},
                                          {"id": "gid://shopify/AppSubscriptionLineItem/2", "plan": {"pricingDetails": {"__typename": "AppUsagePricing"}}}
                                        ]
                                      },
                                      "userErrors": []
                                    }
                                  }
                                }
                                """)));

        SubscriptionCreateResult result = billingClient.createSubscription(
                MERCHANT_ID,
                PricingTier.SHOPIFY_GROWTH,
                "https://app.sanctions.example/billing/callback",
                new BigDecimal("500.00"),
                true
        );

        assertThat(result.appSubscriptionId()).isEqualTo("gid://shopify/AppSubscription/456");
        assertThat(result.usageLineItemId()).isEqualTo("gid://shopify/AppSubscriptionLineItem/2");
        assertThat(result.confirmationUrl()).contains("charges/confirm/123");
        assertThat(result.trialDays()).isEqualTo(7);
    }

    @Test
    void recordsOverageUsageIdempotentlyKeyedByScreeningEventId() {
        UUID screeningEventId = UUID.randomUUID();
        String expectedKey = "screening-" + screeningEventId;

        wireMock.stubFor(post(urlEqualTo("/admin/api/2025-01/graphql.json"))
                .withRequestBody(containing("appUsageRecordCreate"))
                .withRequestBody(containing(expectedKey))
                .withRequestBody(containing("0.15"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": {
                                    "appUsageRecordCreate": {
                                      "appUsageRecord": {
                                        "id": "gid://shopify/AppUsageRecord/888",
                                        "description": "Sanctions screening overage"
                                      },
                                      "userErrors": []
                                    }
                                  }
                                }
                                """)));

        UsageRecordResult first = billingClient.recordOverageUsage(
                MERCHANT_ID, screeningEventId, "gid://shopify/AppSubscriptionLineItem/2", PricingTier.SHOPIFY_GROWTH);
        UsageRecordResult second = billingClient.recordOverageUsage(
                MERCHANT_ID, screeningEventId, "gid://shopify/AppSubscriptionLineItem/2", PricingTier.SHOPIFY_GROWTH);

        assertThat(first.success()).isTrue();
        assertThat(first.deduplicatedLocally()).isFalse();
        assertThat(first.appUsageRecordId()).isEqualTo("gid://shopify/AppUsageRecord/888");
        assertThat(first.idempotencyKey()).isEqualTo(expectedKey);

        assertThat(second.success()).isTrue();
        assertThat(second.deduplicatedLocally()).isTrue();
        assertThat(second.appUsageRecordId()).isEqualTo("gid://shopify/AppUsageRecord/888");

        wireMock.verify(1, postRequestedFor(urlEqualTo("/admin/api/2025-01/graphql.json")));
    }
}
