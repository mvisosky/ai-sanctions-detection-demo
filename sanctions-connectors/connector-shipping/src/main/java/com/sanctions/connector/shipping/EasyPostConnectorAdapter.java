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
 * Phase 2 EasyPost SPI adapter & shipment webhook parser (pre-label purchase sanctions gate).
 */
public class EasyPostConnectorAdapter implements FulfillmentHoldPort, WebhookScreeningParser {

    private final ObjectMapper objectMapper;
    private final Map<String, String> heldShipments = new ConcurrentHashMap<>();

    public EasyPostConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.EASYPOST;
    }

    @Override
    public ScreeningRequest parse(UUID merchantId, String rawPayloadJson) {
        try {
            JsonNode root = objectMapper.readTree(rawPayloadJson);
            JsonNode result = root.has("result") ? root.path("result") : root;
            JsonNode toAddr = result.path("to_address");
            JsonNode customs = result.path("customs_info");
            String shipmentId = JsonParseSupport.firstNonBlank(
                    JsonParseSupport.textOrNull(result, "id"),
                    JsonParseSupport.textOrNull(result, "reference"),
                    "ep-shipment-unknown"
            );
            String partyName = JsonParseSupport.textOrNull(toAddr, "name");
            String company = JsonParseSupport.textOrNull(toAddr, "company");
            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.EASYPOST,
                    shipmentId,
                    shipmentId,
                    partyName == null ? "" : partyName,
                    company,
                    company != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    JsonParseSupport.textOrNull(toAddr, "country"),
                    JsonParseSupport.textOrNull(toAddr, "state"),
                    JsonParseSupport.textOrNull(toAddr, "city"),
                    JsonParseSupport.textOrNull(toAddr, "zip"),
                    null,
                    null,
                    JsonParseSupport.textOrNull(toAddr, "email"),
                    null,
                    null,
                    List.of(),
                    JsonParseSupport.parseDecimal(JsonParseSupport.textOrNull(customs, "customs_value")),
                    JsonParseSupport.textOrNull(customs, "contents_explanation"),
                    JsonParseSupport.extractTitles(customs.path("customs_items"), "description")
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse EasyPost webhook payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "ep-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        heldShipments.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing EasyPost externalHoldId");
        }
        heldShipments.remove(command.externalHoldId());
        return new ReleaseHoldResult(true, null);
    }
}
