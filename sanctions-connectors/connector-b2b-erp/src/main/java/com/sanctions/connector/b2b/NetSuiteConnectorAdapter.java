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
 * Phase 3 NetSuite ERP connector adapter supporting SuiteTalk Sales Order / Vendor screening
 * and compliance approval holds.
 */
public class NetSuiteConnectorAdapter implements FulfillmentHoldPort {

    private final ObjectMapper objectMapper;
    private final Map<String, String> complianceHolds = new ConcurrentHashMap<>();

    public NetSuiteConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.NETSUITE;
    }

    public ScreeningRequest mapSuiteTalkPayload(UUID merchantId, String rawJson) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            String tranId = root.path("tranId").asText(root.path("id").asText("ns-unknown"));
            String companyName = blankToNull(root.path("entity").path("companyName").asText(
                    root.path("companyName").asText("")));
            String contactName = blankToNull(root.path("entity").path("refName").asText(
                    root.path("contactName").asText("")));
            String country = blankToNull(root.path("shippingAddress").path("country").asText(
                    root.path("country").asText("")));
            String taxId = blankToNull(root.path("vatRegNumber").asText(""));
            BigDecimal total = parseDecimal(root.path("total").asText("0"));

            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.NETSUITE,
                    tranId,
                    tranId,
                    contactName != null ? contactName : (companyName == null ? "" : companyName),
                    companyName,
                    companyName != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    country,
                    blankToNull(root.path("shippingAddress").path("state").asText("")),
                    blankToNull(root.path("shippingAddress").path("city").asText("")),
                    blankToNull(root.path("shippingAddress").path("zip").asText("")),
                    blankToNull(root.path("billingAddress").path("country").asText("")),
                    null,
                    blankToNull(root.path("email").asText("")),
                    null,
                    null,
                    taxId != null ? List.of(taxId) : List.of(),
                    total,
                    blankToNull(root.path("memo").asText("")),
                    List.of()
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse NetSuite SuiteTalk payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "ns-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        complianceHolds.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing NetSuite externalHoldId");
        }
        complianceHolds.remove(command.externalHoldId());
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
