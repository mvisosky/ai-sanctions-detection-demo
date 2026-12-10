package com.sanctions.connector.shopify;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.sanctions.connector.shopify.ShopifyCredentialsProvider.ShopifyShopCredentials;
import com.sanctions.domain.spi.FulfillmentHoldPort.HoldCommand;
import com.sanctions.domain.spi.FulfillmentHoldPort.HoldResult;
import com.sanctions.domain.spi.FulfillmentHoldPort.ReleaseHoldCommand;
import com.sanctions.domain.spi.FulfillmentHoldPort.ReleaseHoldResult;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class ShopifyFulfillmentHoldAdapterWireMockTest {

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private static final UUID MERCHANT_ID = UUID.randomUUID();
    private final List<Duration> recordedBackoffs = new ArrayList<>();
    private ShopifyFulfillmentHoldAdapter adapter;

    @BeforeEach
    void setUp() {
        recordedBackoffs.clear();
        ShopifyCredentialsProvider credsProvider = id -> Optional.of(new ShopifyShopCredentials(
                MERCHANT_ID, "demo-shop.myshopify.com", "shpat_test_token", wireMock.baseUrl()));
        ShopifyGraphQlClient graphQlClient = new ShopifyGraphQlClient(
                RestClient.builder()
                        .requestFactory(new JdkClientHttpRequestFactory(
                                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()))
                        .build(),
                new ObjectMapper(),
                "2025-01",
                3,
                recordedBackoffs::add
        );
        adapter = new ShopifyFulfillmentHoldAdapter(credsProvider, graphQlClient);
    }

    @Test
    void appliesHoldWithSanctionsHandleAndDeepLink() {
        wireMock.stubFor(post(urlEqualTo("/admin/api/2025-01/graphql.json"))
                .withHeader("X-Shopify-Access-Token", equalTo("shpat_test_token"))
                .withRequestBody(containing("fulfillmentOrderHold"))
                .withRequestBody(containing("sanctions-check-v1"))
                .withRequestBody(containing("https://app.sanctions.example/cases/123"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": {
                                    "fulfillmentOrderHold": {
                                      "fulfillmentOrder": {"id": "gid://shopify/FulfillmentOrder/555", "status": "ON_HOLD"},
                                      "fulfillmentHold": {
                                        "id": "gid://shopify/FulfillmentHold/999",
                                        "handle": "sanctions-check-v1",
                                        "reason": "HIGH_RISK_OF_FRAUD",
                                        "reasonNotes": "Potential OFAC match. Review case: https://app.sanctions.example/cases/123"
                                      },
                                      "userErrors": []
                                    }
                                  },
                                  "extensions": {
                                    "cost": {
                                      "throttleStatus": {"maximumAvailable": 2000, "currentlyAvailable": 1900, "restoreRate": 100}
                                    }
                                  }
                                }
                                """)));

        HoldResult result = adapter.applyHold(new HoldCommand(
                MERCHANT_ID,
                "gid://shopify/Order/555",
                "gid://shopify/FulfillmentOrder/555",
                "sanctions-check-v1",
                "Potential OFAC match.",
                "https://app.sanctions.example/cases/123"
        ));

        assertThat(result.success()).isTrue();
        assertThat(result.externalHoldId()).isEqualTo("gid://shopify/FulfillmentHold/999");
        assertThat(result.errorMessage()).isNull();
    }

    @Test
    void releasesExactHoldId() {
        wireMock.stubFor(post(urlEqualTo("/admin/api/2025-01/graphql.json"))
                .withRequestBody(containing("fulfillmentOrderReleaseHold"))
                .withRequestBody(containing("gid://shopify/FulfillmentHold/999"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": {
                                    "fulfillmentOrderReleaseHold": {
                                      "fulfillmentOrder": {"id": "gid://shopify/FulfillmentOrder/555", "status": "OPEN"},
                                      "userErrors": []
                                    }
                                  }
                                }
                                """)));

        ReleaseHoldResult result = adapter.releaseHold(new ReleaseHoldCommand(
                MERCHANT_ID,
                "gid://shopify/FulfillmentOrder/555",
                "gid://shopify/FulfillmentHold/999",
                "Verified DOB exclusion false positive"
        ));

        assertThat(result.success()).isTrue();
        assertThat(result.errorMessage()).isNull();
    }

    @Test
    void backsOffAndRetriesOnGraphQlThrottledResponse() {
        wireMock.stubFor(post(urlEqualTo("/admin/api/2025-01/graphql.json"))
                .inScenario("throttle-retry")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "errors": [{"message": "Throttled", "extensions": {"code": "THROTTLED"}}],
                                  "extensions": {
                                    "cost": {
                                      "requestedQueryCost": 60,
                                      "throttleStatus": {"maximumAvailable": 1000, "currentlyAvailable": 10, "restoreRate": 50}
                                    }
                                  }
                                }
                                """))
                .willSetStateTo("RECOVERED"));

        wireMock.stubFor(post(urlEqualTo("/admin/api/2025-01/graphql.json"))
                .inScenario("throttle-retry")
                .whenScenarioStateIs("RECOVERED")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": {
                                    "fulfillmentOrderHold": {
                                      "fulfillmentHold": {"id": "gid://shopify/FulfillmentHold/777"},
                                      "userErrors": []
                                    }
                                  }
                                }
                                """)));

        HoldResult result = adapter.applyHold(new HoldCommand(
                MERCHANT_ID,
                "gid://shopify/Order/777",
                "gid://shopify/FulfillmentOrder/777",
                null,
                "Hold test",
                null
        ));

        assertThat(result.success()).isTrue();
        assertThat(result.externalHoldId()).isEqualTo("gid://shopify/FulfillmentHold/777");
        assertThat(recordedBackoffs).hasSize(1);
        assertThat(recordedBackoffs.get(0).toMillis()).isGreaterThanOrEqualTo(1000L);
        wireMock.verify(2, postRequestedFor(urlEqualTo("/admin/api/2025-01/graphql.json")));
    }
}
