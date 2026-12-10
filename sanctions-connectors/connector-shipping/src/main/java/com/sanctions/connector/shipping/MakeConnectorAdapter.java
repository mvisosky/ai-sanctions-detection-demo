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
 * Phase 2 Make (Integromat) SPI adapter & scenario webhook payload parser.
 */
public class MakeConnectorAdapter implements FulfillmentHoldPort, WebhookScreeningParser {

    private final ObjectMapper objectMapper;
    private final Map<String, String> activeHooks = new ConcurrentHashMap<>();

    public MakeConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.MAKE;
    }

    @Override
    public ScreeningRequest parse(UUID merchantId, String rawPayloadJson) {
        try {
            JsonNode root = objectMapper.readTree(rawPayloadJson);
            JsonNode payload = root.has("data") ? root.path("data") : root;
            String orderId = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(payload, "orderId"),
                    JsonParseSupport.textOrNull(payload, "external_order_id"),
                    "make-" + UUID.randomUUID().toString().substring(0, 8)
            );
            String company = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(payload, "company"),
                    JsonParseSupport.textOrNull(payload, "companyName")
            );
            String partyName = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(payload, "partyName"),
                    JsonParseSupport.textOrNull(payload, "fullName")
            );
            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.MAKE,
                    orderId,
                    orderId,
                    partyName == null ? "" : partyName,
                    company,
                    company != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    JsonParseSupport.firstNonBlank(JsonParseSupport.textOrNull(payload, "shippingCountry"),
                            JsonParseSupport.textOrNull(payload, "countryCode")),
                    JsonParseSupport.textOrNull(payload, "shippingRegion"),
                    JsonParseSupport.textOrNull(payload, "shippingCity"),
                    JsonParseSupport.textOrNull(payload, "shippingPostalCode"),
                    JsonParseSupport.textOrNull(payload, "billingCountry"),
                    JsonParseSupport.textOrNull(payload, "ipAddress"),
                    JsonParseSupport.textOrNull(payload, "email"),
                    JsonParseSupport.textOrNull(payload, "birthDate"),
                    payload.hasNonNull("birthYear") ? payload.get("birthYear").asInt() : null,
                    List.of(),
                    JsonParseSupport.parseDecimal(JsonParseSupport.textOrNull(payload, "orderValueUsd")),
                    JsonParseSupport.textOrNull(payload, "note"),
                    List.of()
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse Make webhook payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "make-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        activeHooks.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing Make externalHoldId");
        }
        activeHooks.remove(command.externalHoldId());
        return new ReleaseHoldResult(true, null);
    }
}
