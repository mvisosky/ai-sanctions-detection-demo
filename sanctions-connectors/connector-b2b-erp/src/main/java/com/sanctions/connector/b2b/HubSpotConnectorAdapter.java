package com.sanctions.connector.b2b;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 3 HubSpot CRM connector adapter for Company/Deal sanctions screening
 * and compliance hold property updates.
 */
public class HubSpotConnectorAdapter implements FulfillmentHoldPort {

    private final ObjectMapper objectMapper;
    private final Map<String, String> dealHolds = new ConcurrentHashMap<>();

    public HubSpotConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.HUBSPOT;
    }

    public ScreeningRequest mapCompanyOrDeal(UUID merchantId, String rawJson) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            JsonNode props = root.has("properties") ? root.path("properties") : root;
            String objectId = root.path("id").asText("hs-unknown");
            String companyName = blankToNull(props.path("name").asText(props.path("company").asText("")));
            String contactName = blankToNull(
                    (props.path("firstname").asText("") + " " + props.path("lastname").asText("")).trim());
            String country = blankToNull(props.path("country").asText(""));
            BigDecimal amount = parseDecimal(props.path("amount").asText("0"));

            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.HUBSPOT,
                    objectId,
                    objectId,
                    contactName != null ? contactName : (companyName == null ? "" : companyName),
                    companyName,
                    companyName != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    country,
                    blankToNull(props.path("state").asText("")),
                    blankToNull(props.path("city").asText("")),
                    blankToNull(props.path("zip").asText("")),
                    country,
                    null,
                    blankToNull(props.path("email").asText("")),
                    null,
                    null,
                    List.of(),
                    amount,
                    blankToNull(props.path("description").asText("")),
                    List.of()
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse HubSpot CRM payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "hs-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        dealHolds.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing HubSpot externalHoldId");
        }
        dealHolds.remove(command.externalHoldId());
        return new ReleaseHoldResult(true, null);
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static BigDecimal parseDecimal(String raw) {
        try {
            return new BigDecimal(raw.trim());
        } catch (Exception ex) {
            return BigDecimal.ZERO;
        }
    }
}
