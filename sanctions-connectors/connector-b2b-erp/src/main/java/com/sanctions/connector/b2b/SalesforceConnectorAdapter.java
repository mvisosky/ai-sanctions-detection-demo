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
 * Phase 3 Salesforce CRM connector adapter for Account/Opportunity sanctions screening
 * and compliance stage-gate holds.
 */
public class SalesforceConnectorAdapter implements FulfillmentHoldPort {

    private final ObjectMapper objectMapper;
    private final Map<String, String> complianceLocks = new ConcurrentHashMap<>();

    public SalesforceConnectorAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConnectorType connectorType() {
        return ConnectorType.SALESFORCE;
    }

    public ScreeningRequest mapAccountOrOpportunity(UUID merchantId, String rawJson) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            String recordId = root.path("Id").asText("sf-unknown");
            String accountName = blankToNull(root.path("AccountName").asText(root.path("Name").asText("")));
            String contactName = blankToNull(root.path("PrimaryContactName").asText(""));
            String country = blankToNull(root.path("ShippingCountryCode").asText(
                    root.path("BillingCountryCode").asText("")));
            String lei = blankToNull(root.path("LEI__c").asText(""));
            BigDecimal amount = parseDecimal(root.path("Amount").asText("0"));

            return new ScreeningRequest(
                    merchantId,
                    ConnectorType.SALESFORCE,
                    recordId,
                    recordId,
                    contactName != null ? contactName : (accountName == null ? "" : accountName),
                    accountName,
                    accountName != null ? EntitySchemaType.COMPANY : EntitySchemaType.PERSON,
                    country,
                    blankToNull(root.path("ShippingState").asText("")),
                    blankToNull(root.path("ShippingCity").asText("")),
                    blankToNull(root.path("ShippingPostalCode").asText("")),
                    blankToNull(root.path("BillingCountryCode").asText("")),
                    null,
                    blankToNull(root.path("ContactEmail__c").asText("")),
                    null,
                    null,
                    lei != null ? List.of(lei) : List.of(),
                    amount,
                    blankToNull(root.path("Description").asText("")),
                    List.of()
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse Salesforce CRM payload", ex);
        }
    }

    @Override
    public HoldResult applyHold(HoldCommand command) {
        String holdId = "sf-hold-" + command.externalOrderId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        complianceLocks.put(holdId, command.externalOrderId());
        return new HoldResult(true, holdId, null);
    }

    @Override
    public ReleaseHoldResult releaseHold(ReleaseHoldCommand command) {
        if (command.externalHoldId() == null || command.externalHoldId().isBlank()) {
            return new ReleaseHoldResult(false, "Missing Salesforce externalHoldId");
        }
        complianceLocks.remove(command.externalHoldId());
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
