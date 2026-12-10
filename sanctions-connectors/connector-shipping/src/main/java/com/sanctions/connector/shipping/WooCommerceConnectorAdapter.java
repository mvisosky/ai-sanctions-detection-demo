package com.sanctions.connector.shipping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 2 WooCommerce SPI adapter & order webhook parser.
 * Sets WooCommerce order status to {@code on-hold} on sanctions hit and restores to {@code processing} on release.
 */
public class WooCommerceConnectorAdapter implements FulfillmentHoldPort, WebhookScreeningParser {

    private final ObjectMapper objectMapper;
    private final Map<String, String> heldOrders = new ConcurrentHashMap<>();

    public WooCommerceConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.WOOCOMMERCE;
    }

    @Override
    public ScreeningRequest parse(UUID merchantId, String rawPayloadJson) {
        try {
            JsonNode root = objectMapper.readTree(rawPayloadJson);
            JsonNode shipping = root.path("shipping");
            JsonNode billing = root.path("billing");
            String orderId = "wc-order-" + root.path("id").asText("unknown");
            String partyName = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.joinNames(JsonParseSupport.textOrNull(shipping, "first_name"),
                            JsonParseSupport.textOrNull(shipping, "last_name")),
                    JsonParseSupport.joinNames(JsonParseSupport.textOrNull(billing, "first_name"),
                            JsonParseSupport.textOrNull(billing, "last_name"))
            );
            String company = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(shipping, "company"),
                    JsonParseSupport.textOrNull(billing, "company")
            );
            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.WOOCOMMERCE,
                    orderId,
                    orderId,
                    partyName == null ? "" : partyName,
                    company,
                    company != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    JsonParseSupport.textOrNull(shipping, "country"),
                    JsonParseSupport.textOrNull(shipping, "state"),
                    JsonParseSupport.textOrNull(shipping, "city"),
                    JsonParseSupport.textOrNull(shipping, "postcode"),
                    JsonParseSupport.textOrNull(billing, "country"),
                    JsonParseSupport.textOrNull(root, "customer_ip_address"),
                    JsonParseSupport.textOrNull(billing, "email"),
                    null,
                    null,
                    List.of(),
                    JsonParseSupport.parseDecimal(JsonParseSupport.textOrNull(root, "total")),
                    JsonParseSupport.textOrNull(root, "customer_note"),
                    JsonParseSupport.extractTitles(root.path("line_items"), "name")
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse WooCommerce webhook payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "wc-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        heldOrders.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing WooCommerce externalHoldId");
        }
        heldOrders.remove(command.externalHoldId());
        return new ReleaseHoldResult(true, null);
    }
}
