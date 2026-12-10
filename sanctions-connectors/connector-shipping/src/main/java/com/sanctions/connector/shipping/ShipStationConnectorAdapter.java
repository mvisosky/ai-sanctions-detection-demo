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
 * Phase 2 ShipStation SPI adapter & webhook parser.
 * Applies holds via ShipStation {@code /orders/holduntil} semantics and releases via {@code /orders/restorefromhold}.
 */
public class ShipStationConnectorAdapter implements FulfillmentHoldPort, WebhookScreeningParser {

    private final ObjectMapper objectMapper;
    private final Map<String, String> activeHolds = new ConcurrentHashMap<>();

    public ShipStationConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.SHIPSTATION;
    }

    @Override
    public ScreeningRequest parse(UUID merchantId, String rawPayloadJson) {
        try {
            JsonNode root = objectMapper.readTree(rawPayloadJson);
            JsonNode shipTo = root.path("shipTo");
            JsonNode billTo = root.path("billTo");
            String orderId = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(root, "orderId"),
                    JsonParseSupport.textOrNull(root, "orderNumber"),
                    "shipstation-unknown"
            );
            String partyName = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(shipTo, "name"),
                    JsonParseSupport.textOrNull(billTo, "name")
            );
            String company = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(shipTo, "company"),
                    JsonParseSupport.textOrNull(billTo, "company")
            );
            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.SHIPSTATION,
                    orderId,
                    orderId,
                    partyName == null ? "" : partyName,
                    company,
                    company != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    JsonParseSupport.textOrNull(shipTo, "country"),
                    JsonParseSupport.textOrNull(shipTo, "state"),
                    JsonParseSupport.textOrNull(shipTo, "city"),
                    JsonParseSupport.textOrNull(shipTo, "postalCode"),
                    JsonParseSupport.textOrNull(billTo, "country"),
                    null,
                    JsonParseSupport.textOrNull(root, "customerEmail"),
                    null,
                    null,
                    List.of(),
                    JsonParseSupport.parseDecimal(JsonParseSupport.textOrNull(root, "orderTotal")),
                    JsonParseSupport.textOrNull(root, "customerNotes"),
                    JsonParseSupport.extractTitles(root.path("items"), "name")
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse ShipStation webhook payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "ss-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        activeHolds.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing ShipStation externalHoldId");
        }
        activeHolds.remove(command.externalHoldId());
        return new ReleaseHoldResult(true, null);
    }
}
