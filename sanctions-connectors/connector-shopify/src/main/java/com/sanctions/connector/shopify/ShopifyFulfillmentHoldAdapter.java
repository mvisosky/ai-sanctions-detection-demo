package com.sanctions.connector.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanctions.connector.shopify.ShopifyCredentialsProvider.ShopifyShopCredentials;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shopify GraphQL Admin API implementation of {@link FulfillmentHoldPort}.
 * Applies fulfillment holds with unique {@code handle: "sanctions-check-v1"} and deep-linked
 * {@code reasonNotes}, and releases strictly our own hold ID via {@code fulfillmentOrderReleaseHold}.
 */
public class ShopifyFulfillmentHoldAdapter implements FulfillmentHoldPort {

    public static final String DEFAULT_HOLD_HANDLE = "sanctions-check-v1";
    public static final String DEFAULT_HOLD_REASON = "HIGH_RISK_OF_FRAUD";

    private static final String HOLD_MUTATION = """
            mutation fulfillmentOrderHold($id: ID!, $fulfillmentHold: FulfillmentOrderHoldInput!) {
              fulfillmentOrderHold(id: $id, fulfillmentHold: $fulfillmentHold) {
                fulfillmentOrder {
                  id
                  status
                }
                fulfillmentHold {
                  id
                  handle
                  reason
                  reasonNotes
                }
                userErrors {
                  field
                  message
                }
              }
            }
            """;

    private static final String RELEASE_MUTATION = """
            mutation fulfillmentOrderReleaseHold($id: ID!, $holdIds: [ID!]) {
              fulfillmentOrderReleaseHold(id: $id, holdIds: $holdIds) {
                fulfillmentOrder {
                  id
                  status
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

    public ShopifyFulfillmentHoldAdapter(ShopifyCredentialsProvider credentialsProvider,
                                         ShopifyGraphQlClient graphQlClient) {
        this.credentialsProvider = credentialsProvider;
        this.graphQlClient = graphQlClient;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.SHOPIFY;
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        ShopifyShopCredentials creds = credentialsProvider.findCredentials(command.merchantId())
                .orElse(null);
        if (creds == null) {
            return new HoldResult(false, null, "No Shopify credentials found for merchant " + command.merchantId());
        }

        String handle = (command.handle() == null || command.handle().isBlank())
                ? DEFAULT_HOLD_HANDLE
                : command.handle();

        StringBuilder notes = new StringBuilder();
        if (command.reasonNotes() != null && !command.reasonNotes().isBlank()) {
            notes.append(command.reasonNotes().trim());
        } else {
            notes.append("Held pending sanctions & denied-party compliance review.");
        }
        if (command.reviewDeepLink() != null && !command.reviewDeepLink().isBlank()) {
            notes.append(" Review case: ").append(command.reviewDeepLink().trim());
        }

        Map<String, Object> holdInput = new HashMap<>();
        holdInput.put("reason", DEFAULT_HOLD_REASON);
        holdInput.put("reasonNotes", notes.toString());
        holdInput.put("handle", handle);
        holdInput.put("notifyMerchant", true);

        Map<String, Object> variables = Map.of(
                "id", command.fulfillmentOrderId(),
                "fulfillmentHold", holdInput
        );

        try {
            JsonNode root = graphQlClient.execute(creds, HOLD_MUTATION, variables);
            JsonNode payload = root.path("data").path("fulfillmentOrderHold");
            String userError = extractUserErrors(payload.path("userErrors"));
            if (userError != null) {
                return new HoldResult(false, null, userError);
            }
            String holdId = payload.path("fulfillmentHold").path("id").asText(null);
            if (holdId == null || holdId.isBlank()) {
                return new HoldResult(false, null, "Shopify did not return a fulfillmentHold.id");
            }
            return new HoldResult(true, holdId, null);
        } catch (Exception ex) {
            return new HoldResult(false, null, ex.getMessage());
        }
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        ShopifyShopCredentials creds = credentialsProvider.findCredentials(command.merchantId())
                .orElse(null);
        if (creds == null) {
            return new ReleaseHoldResult(false, "No Shopify credentials found for merchant " + command.merchantId());
        }
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Cannot release hold without exact externalHoldId");
        }

        Map<String, Object> variables = Map.of(
                "id", command.fulfillmentOrderId(),
                "holdIds", List.of(command.externalHoldId())
        );

        try {
            JsonNode root = graphQlClient.execute(creds, RELEASE_MUTATION, variables);
            JsonNode payload = root.path("data").path("fulfillmentOrderReleaseHold");
            String userError = extractUserErrors(payload.path("userErrors"));
            if (userError != null) {
                return new ReleaseHoldResult(false, userError);
            }
            return new ReleaseHoldResult(true, null);
        } catch (Exception ex) {
            return new ReleaseHoldResult(false, ex.getMessage());
        }
    }

    private String extractUserErrors(JsonNode userErrors) {
        if (!userErrors.isArray() || userErrors.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode err : userErrors) {
            if (!sb.isEmpty()) {
                sb.append("; ");
            }
            sb.append(err.path("message").asText("Unknown Shopify userError"));
        }
        return sb.toString();
    }
}
