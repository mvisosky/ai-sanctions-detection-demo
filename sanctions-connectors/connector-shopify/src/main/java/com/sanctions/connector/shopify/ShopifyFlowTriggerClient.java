package com.sanctions.connector.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanctions.connector.shopify.ShopifyCredentialsProvider.ShopifyShopCredentials;
import com.sanctions.domain.screening.ProgramTier;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Fires the custom Shopify Flow trigger ("Order Flagged for Sanctions Review") via GraphQL
 * {@code flowTriggerReceive} so merchants can automate internal Slack/email/ERP notifications.
 */
public class ShopifyFlowTriggerClient {

    public static final String TRIGGER_HANDLE = "order-flagged-for-sanctions-review";
    public static final String TRIGGER_TITLE = "Order Flagged for Sanctions Review";

    private static final String FLOW_TRIGGER_MUTATION = """
            mutation flowTriggerReceive($handle: String!, $payload: JSON!) {
              flowTriggerReceive(handle: $handle, payload: $payload) {
                userErrors {
                  field
                  message
                }
              }
            }
            """;

    private final ShopifyCredentialsProvider credentialsProvider;
    private final ShopifyGraphQlClient graphQlClient;

    public ShopifyFlowTriggerClient(ShopifyCredentialsProvider credentialsProvider,
                                    ShopifyGraphQlClient graphQlClient) {
        this.credentialsProvider = credentialsProvider;
        this.graphQlClient = graphQlClient;
    }

    public FlowTriggerResult fireOrderFlaggedTrigger(OrderFlaggedFlowEvent event) {
        ShopifyShopCredentials creds = credentialsProvider.findCredentials(event.merchantId()).orElse(null);
        if (creds == null) {
            return new FlowTriggerResult(false, "Missing Shopify credentials for merchant " + event.merchantId());
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", event.shopifyOrderGid());
        payload.put("screening_event_id", event.screeningEventId().toString());
        payload.put("match_score", event.matchScore());
        payload.put("program_tier", event.programTier() != null ? event.programTier().name() : "UNKNOWN");
        payload.put("matched_entity_name", event.matchedEntityName() == null ? "" : event.matchedEntityName());
        payload.put("review_url", event.reviewDeepLink() == null ? "" : event.reviewDeepLink());
        payload.put("trigger_title", TRIGGER_TITLE);

        Map<String, Object> variables = Map.of(
                "handle", TRIGGER_HANDLE,
                "payload", payload
        );

        try {
            JsonNode root = graphQlClient.execute(creds, FLOW_TRIGGER_MUTATION, variables);
            JsonNode errors = root.path("data").path("flowTriggerReceive").path("userErrors");
            if (errors.isArray() && !errors.isEmpty()) {
                return new FlowTriggerResult(false, errors.get(0).path("message").asText("Flow trigger error"));
            }
            return new FlowTriggerResult(true, null);
        } catch (Exception ex) {
            return new FlowTriggerResult(false, ex.getMessage());
        }
    }

    public record OrderFlaggedFlowEvent(
            UUID merchantId,
            String shopifyOrderGid,
            UUID screeningEventId,
            double matchScore,
            ProgramTier programTier,
            String matchedEntityName,
            String reviewDeepLink
    ) {}

    public record FlowTriggerResult(boolean triggered, String errorMessage) {}
}
