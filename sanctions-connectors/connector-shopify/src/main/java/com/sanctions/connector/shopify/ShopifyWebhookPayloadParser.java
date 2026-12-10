package com.sanctions.connector.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ScreeningRequest;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Maps Shopify {@code orders/create} and {@code customers/create} webhook JSON payloads
 * into canonical {@link ScreeningRequest} objects.
 */
public class ShopifyWebhookPayloadParser {

    private final ObjectMapper objectMapper;

    public ShopifyWebhookPayloadParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public ScreeningRequest parseOrderWebhook(UUID merchantId, String rawJson) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            String orderId = textOrDefault(root, "admin_graphql_api_id",
                    "gid://shopify/Order/" + root.path("id").asText("unknown"));
            String fulfillmentOrderId = textOrNull(root, "fulfillment_order_id");
            if (fulfillmentOrderId == null) {
                fulfillmentOrderId = "gid://shopify/FulfillmentOrder/" + root.path("id").asText("unknown");
            }

            JsonNode shipping = root.path("shipping_address");
            JsonNode billing = root.path("billing_address");
            JsonNode customer = root.path("customer");

            String partyName = firstNonBlank(
                    textOrNull(shipping, "name"),
                    joinNames(textOrNull(shipping, "first_name"), textOrNull(shipping, "last_name")),
                    textOrNull(billing, "name"),
                    joinNames(textOrNull(customer, "first_name"), textOrNull(customer, "last_name"))
            );
            String companyName = firstNonBlank(
                    textOrNull(shipping, "company"),
                    textOrNull(billing, "company")
            );

            EntitySchemaType typeHint = (companyName != null && !companyName.isBlank())
                    ? EntitySchemaType.COMPANY
                    : EntitySchemaType.PERSON;

            BigDecimal orderValue = parseDecimal(textOrNull(root, "total_price"));

            List<String> lineItems = new ArrayList<>();
            JsonNode itemsNode = root.path("line_items");
            if (itemsNode.isArray()) {
                for (JsonNode item : itemsNode) {
                    String title = textOrNull(item, "title");
                    if (title != null && !title.isBlank()) {
                        lineItems.add(title);
                    }
                }
            }

            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.SHOPIFY,
                    orderId,
                    fulfillmentOrderId,
                    partyName == null ? "" : partyName,
                    companyName,
                    typeHint,
                    textOrNull(shipping, "country_code"),
                    firstNonBlank(textOrNull(shipping, "province"), textOrNull(shipping, "province_code")),
                    textOrNull(shipping, "city"),
                    textOrNull(shipping, "zip"),
                    textOrNull(billing, "country_code"),
                    firstNonBlank(textOrNull(root, "browser_ip"),
                            textOrNull(root.path("client_details"), "browser_ip")),
                    firstNonBlank(textOrNull(root, "email"), textOrNull(customer, "email")),
                    null,
                    null,
                    List.of(),
                    orderValue,
                    textOrNull(root, "note"),
                    lineItems
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse Shopify order webhook JSON", ex);
        }
    }

    public ScreeningRequest parseCustomerWebhook(UUID merchantId, String rawJson) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            JsonNode addr = root.path("default_address");
            String partyName = firstNonBlank(
                    joinNames(textOrNull(root, "first_name"), textOrNull(root, "last_name")),
                    textOrNull(addr, "name")
            );
            String company = textOrNull(addr, "company");
            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.SHOPIFY,
                    "gid://shopify/Customer/" + root.path("id").asText("unknown"),
                    null,
                    partyName == null ? "" : partyName,
                    company,
                    (company != null && !company.isBlank()) ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    textOrNull(addr, "country_code"),
                    textOrNull(addr, "province"),
                    textOrNull(addr, "city"),
                    textOrNull(addr, "zip"),
                    textOrNull(addr, "country_code"),
                    null,
                    textOrNull(root, "email"),
                    null,
                    null,
                    List.of(),
                    BigDecimal.ZERO,
                    textOrNull(root, "note"),
                    List.of()
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse Shopify customer webhook JSON", ex);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String val = node.get(field).asText();
        return val == null || val.isBlank() ? null : val.trim();
    }

    private static String textOrDefault(JsonNode node, String field, String fallback) {
        String val = textOrNull(node, field);
        return val != null ? val : fallback;
    }

    private static String joinNames(String first, String last) {
        if (first == null && last == null) return null;
        return ((first == null ? "" : first) + " " + (last == null ? "" : last)).trim();
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    private static BigDecimal parseDecimal(String value) {
        if (value == null || value.isBlank()) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }
}
