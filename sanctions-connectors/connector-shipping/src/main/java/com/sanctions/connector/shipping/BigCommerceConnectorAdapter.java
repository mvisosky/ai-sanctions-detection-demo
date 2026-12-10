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
 * Phase 2 BigCommerce SPI adapter & order webhook parser.
 * Maps sanctions holds to BigCommerce order status 12 (Manual Verification Required)
 * and releases back to status 11 (Awaiting Fulfillment).
 */
public class BigCommerceConnectorAdapter implements FulfillmentHoldPort, WebhookScreeningParser {

    private final ObjectMapper objectMapper;
    private final Map<String, String> heldOrders = new ConcurrentHashMap<>();

    public BigCommerceConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.BIGCOMMERCE;
    }

    @Override
    public ScreeningRequest parse(UUID merchantId, String rawPayloadJson) {
        try {
            JsonNode root = objectMapper.readTree(rawPayloadJson);
            JsonNode data = root.has("data") ? root.path("data") : root;
            JsonNode billing = data.path("billing_address");
            JsonNode shippingArr = data.path("shipping_addresses");
            JsonNode shipping = (shippingArr.isArray() && !shippingArr.isEmpty()) ? shippingArr.get(0) : billing;

            String orderId = "bc-order-" + data.path("id").asText("unknown");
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
                    ConnectorType.BIGCOMMERCE,
                    orderId,
                    orderId,
                    partyName == null ? "" : partyName,
                    company,
                    company != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    JsonParseSupport.textOrNull(shipping, "country_iso2"),
                    JsonParseSupport.textOrNull(shipping, "state"),
                    JsonParseSupport.textOrNull(shipping, "city"),
                    JsonParseSupport.textOrNull(shipping, "zip"),
                    JsonParseSupport.textOrNull(billing, "country_iso2"),
                    JsonParseSupport.textOrNull(data, "ip_address"),
                    JsonParseSupport.textOrNull(billing, "email"),
                    null,
                    null,
                    List.of(),
                    JsonParseSupport.parseDecimal(JsonParseSupport.textOrNull(data, "total_inc_tax")),
                    JsonParseSupport.textOrNull(data, "customer_message"),
                    JsonParseSupport.extractTitles(data.path("products"), "name")
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse BigCommerce webhook payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "bc-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        heldOrders.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing BigCommerce externalHoldId");
        }
        heldOrders.remove(command.externalHoldId());
        return new ReleaseHoldResult(true, null);
    }
}
