package com.sanctions.connector.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanctions.connector.shopify.ShopifyCredentialsProvider.ShopifyShopCredentials;
import com.sanctions.domain.billing.PricingTier;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shopify Billing GraphQL client supporting:
 * <ul>
 *   <li>{@code appSubscriptionCreate} for Starter ($29/100/$0.20), Growth ($79/500/$0.15), and Scale ($199/2000/$0.10) + 7-day trial</li>
 *   <li>Idempotent {@code appUsageRecordCreate} keyed by {@code screening_event_id}</li>
 * </ul>
 */
public class ShopifyBillingClient {

    private static final String SUBSCRIPTION_CREATE_MUTATION = """
            mutation appSubscriptionCreate(
              $name: String!,
              $returnUrl: URL!,
              $trialDays: Int!,
              $test: Boolean,
              $lineItems: [AppSubscriptionLineItemInput!]!
            ) {
              appSubscriptionCreate(
                name: $name,
                returnUrl: $returnUrl,
                trialDays: $trialDays,
                test: $test,
                lineItems: $lineItems
              ) {
                confirmationUrl
                appSubscription {
                  id
                  status
                  lineItems {
                    id
                    plan {
                      pricingDetails {
                        __typename
                      }
                    }
                  }
                }
                userErrors {
                  field
                  message
                }
              }
            }
            """;

    private static final String USAGE_RECORD_CREATE_MUTATION = """
            mutation appUsageRecordCreate(
              $subscriptionLineItemId: ID!,
              $description: String!,
              $price: MoneyInput!,
              $idempotencyKey: String!
            ) {
              appUsageRecordCreate(
                subscriptionLineItemId: $subscriptionLineItemId,
                description: $description,
                price: $price,
                idempotencyKey: $idempotencyKey
              ) {
                appUsageRecord {
                  id
                  description
                }
                userErrors {
                  field
                  message
                }
              }
            }
            """;

    private final ShopifyCredentialsProvider credentialsProvider;
    private final ShopifyGraphQlClient graphQlClient;
    private final UsageIdempotencyStore idempotencyStore;

    public ShopifyBillingClient(ShopifyCredentialsProvider credentialsProvider,
                                ShopifyGraphQlClient graphQlClient) {
        this(credentialsProvider, graphQlClient, new InMemoryUsageIdempotencyStore());
    }

    public ShopifyBillingClient(ShopifyCredentialsProvider credentialsProvider,
                                ShopifyGraphQlClient graphQlClient,
                                UsageIdempotencyStore idempotencyStore) {
        this.credentialsProvider = credentialsProvider;
        this.graphQlClient = graphQlClient;
        this.idempotencyStore = idempotencyStore == null ? new InMemoryUsageIdempotencyStore() : idempotencyStore;
    }

    public SubscriptionCreateResult createSubscription(UUID merchantId,
                                                       PricingTier tier,
                                                       String returnUrl,
                                                       BigDecimal usageCappedAmountUsd,
                                                       boolean testCharge) {
        ShopifyShopCredentials creds = credentialsProvider.findCredentials(merchantId)
                .orElseThrow(() -> new IllegalStateException("Missing Shopify credentials for merchant " + merchantId));

        BigDecimal cappedAmount = usageCappedAmountUsd != null ? usageCappedAmountUsd : new BigDecimal("500.00");
        String terms = String.format(
                "Includes %d order screenings/month; overage $%s USD per additional screening.",
                tier.includedScreenings(), tier.overagePerScreeningUsd().toPlainString()
        );

        Map<String, Object> recurringLineItem = Map.of(
                "plan", Map.of(
                        "appRecurringPricingDetails", Map.of(
                                "price", Map.of("amount", tier.monthlyBaseUsd().toPlainString(), "currencyCode", "USD"),
                                "interval", "EVERY_30_DAYS"
                        )
                )
        );

        Map<String, Object> usageLineItem = Map.of(
                "plan", Map.of(
                        "appUsagePricingDetails", Map.of(
                                "terms", terms,
                                "cappedAmount", Map.of("amount", cappedAmount.toPlainString(), "currencyCode", "USD")
                        )
                )
        );

        Map<String, Object> variables = Map.of(
                "name", "Sanctions Guard — " + tier.name(),
                "returnUrl", returnUrl,
                "trialDays", tier.trialDays(),
                "test", testCharge,
                "lineItems", List.of(recurringLineItem, usageLineItem)
        );

        JsonNode root = graphQlClient.execute(creds, SUBSCRIPTION_CREATE_MUTATION, variables);
        JsonNode payload = root.path("data").path("appSubscriptionCreate");
        JsonNode errors = payload.path("userErrors");
        if (errors.isArray() && !errors.isEmpty()) {
            throw new IllegalStateException("Shopify appSubscriptionCreate failed: " + errors.get(0).path("message").asText());
        }

        String confirmationUrl = payload.path("confirmationUrl").asText();
        JsonNode subscription = payload.path("appSubscription");
        String subscriptionId = subscription.path("id").asText();
        String usageLineItemId = null;
        for (JsonNode li : subscription.path("lineItems")) {
            String typeName = li.path("plan").path("pricingDetails").path("__typename").asText("");
            if ("AppUsagePricing".equals(typeName)) {
                usageLineItemId = li.path("id").asText();
            }
        }

        return new SubscriptionCreateResult(subscriptionId, usageLineItemId, confirmationUrl, tier, tier.trialDays());
    }

    /**
     * Records a metered overage usage charge idempotently keyed by {@code screening_event_id}.
     * Repeated calls for the same {@code (merchantId, screeningEventId)} return the previously
     * recorded usage ID without issuing a duplicate Shopify GraphQL mutation.
     */
    public UsageRecordResult recordOverageUsage(UUID merchantId,
                                                UUID screeningEventId,
                                                String subscriptionLineItemId,
                                                PricingTier tier) {
        String idempotencyKey = "screening-" + screeningEventId;
        Optional<String> existing = idempotencyStore.findRecordedUsageId(merchantId, screeningEventId);
        if (existing.isPresent()) {
            return new UsageRecordResult(true, existing.get(), idempotencyKey, true, null);
        }

        ShopifyShopCredentials creds = credentialsProvider.findCredentials(merchantId).orElse(null);
        if (creds == null) {
            return new UsageRecordResult(false, null, idempotencyKey, false,
                    "Missing Shopify credentials for merchant " + merchantId);
        }

        Map<String, Object> variables = Map.of(
                "subscriptionLineItemId", subscriptionLineItemId,
                "description", "Sanctions screening overage for event " + screeningEventId,
                "price", Map.of(
                        "amount", tier.overagePerScreeningUsd().toPlainString(),
                        "currencyCode", "USD"
                ),
                "idempotencyKey", idempotencyKey
        );

        JsonNode root = graphQlClient.execute(creds, USAGE_RECORD_CREATE_MUTATION, variables);
        JsonNode payload = root.path("data").path("appUsageRecordCreate");
        JsonNode errors = payload.path("userErrors");
        if (errors.isArray() && !errors.isEmpty()) {
            return new UsageRecordResult(false, null, idempotencyKey, false,
                    errors.get(0).path("message").asText("Usage record creation error"));
        }

        String usageRecordId = payload.path("appUsageRecord").path("id").asText();
        idempotencyStore.recordUsageId(merchantId, screeningEventId, usageRecordId);
        return new UsageRecordResult(true, usageRecordId, idempotencyKey, false, null);
    }

    public record SubscriptionCreateResult(
            String appSubscriptionId,
            String usageLineItemId,
            String confirmationUrl,
            PricingTier pricingTier,
            int trialDays
    ) {}

    public record UsageRecordResult(
            boolean success,
            String appUsageRecordId,
            String idempotencyKey,
            boolean deduplicatedLocally,
            String errorMessage
    ) {}

    public interface UsageIdempotencyStore {
        Optional<String> findRecordedUsageId(UUID merchantId, UUID screeningEventId);
        void recordUsageId(UUID merchantId, UUID screeningEventId, String externalUsageRecordId);
    }

    public static class InMemoryUsageIdempotencyStore implements UsageIdempotencyStore {
        private final Map<String, String> recorded = new ConcurrentHashMap<>();

        @Override
        public Optional<String> findRecordedUsageId(UUID merchantId, UUID screeningEventId) {
            return Optional.ofNullable(recorded.get(merchantId + ":" + screeningEventId));
        }

        @Override
        public void recordUsageId(UUID merchantId, UUID screeningEventId, String externalUsageRecordId) {
            recorded.putIfAbsent(merchantId + ":" + screeningEventId, externalUsageRecordId);
        }
    }
}
