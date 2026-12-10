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
 * Phase 2 Zapier SPI adapter & webhook trigger/action payload parser.
 */
public class ZapierConnectorAdapter implements FulfillmentHoldPort, WebhookScreeningParser {

    private final ObjectMapper objectMapper;
    private final Map<String, String> activeHooks = new ConcurrentHashMap<>();

    public ZapierConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.ZAPIER;
    }

    @Override
    public ScreeningRequest parse(UUID merchantId, String rawPayloadJson) {
        try {
            JsonNode root = objectMapper.readTree(rawPayloadJson);
            String orderId = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(root, "external_order_id"),
                    JsonParseSupport.textOrNull(root, "order_id"),
                    "zapier-" + UUID.randomUUID().toString().substring(0, 8)
            );
            String company = JsonParseSupport.textOrNull(root, "company_name");
            String partyName = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(root, "party_name"),
                    JsonParseSupport.textOrNull(root, "customer_name")
            );
            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.ZAPIER,
                    orderId,
                    JsonParseSupport.firstNonBlank(JsonParseSupport.textOrNull(root, "fulfillment_order_id"), orderId),
                    partyName == null ? "" : partyName,
                    company,
                    company != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    JsonParseSupport.firstNonBlank(JsonParseSupport.textOrNull(root, "shipping_country"),
                            JsonParseSupport.textOrNull(root, "country")),
                    JsonParseSupport.textOrNull(root, "shipping_region"),
                    JsonParseSupport.textOrNull(root, "shipping_city"),
                    JsonParseSupport.textOrNull(root, "shipping_postal_code"),
                    JsonParseSupport.textOrNull(root, "billing_country"),
                    JsonParseSupport.textOrNull(root, "checkout_ip"),
                    JsonParseSupport.textOrNull(root, "email"),
                    JsonParseSupport.textOrNull(root, "birth_date"),
                    root.hasNonNull("birth_year") ? root.get("birth_year").asInt() : null,
                    List.of(),
                    JsonParseSupport.parseDecimal(JsonParseSupport.textOrNull(root, "order_value_usd")),
                    JsonParseSupport.textOrNull(root, "order_note"),
                    List.of()
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse Zapier webhook payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "zap-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        activeHooks.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing Zapier externalHoldId");
        }
        activeHooks.remove(command.externalHoldId());
        return new ReleaseHoldResult(true, null);
    }
}
