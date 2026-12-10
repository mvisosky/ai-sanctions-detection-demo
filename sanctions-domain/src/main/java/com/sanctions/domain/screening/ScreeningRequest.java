package com.sanctions.domain.screening;

import com.sanctions.domain.billing.ConnectorType;
import java.io.Serializable;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public record ScreeningRequest(
        UUID merchantId,
        ConnectorType connectorType,
        String externalOrderId,
        String fulfillmentOrderId,
        String partyName,
        String companyName,
        EntitySchemaType entityTypeHint,
        String shippingCountry,
        String shippingRegion,
        String shippingCity,
        String shippingPostalCode,
        String billingCountry,
        String checkoutIp,
        String email,
        String birthDate,
        Integer birthYear,
        List<String> idNumbers,
        BigDecimal orderValueUsd,
        String orderNote,
        List<String> lineItemTitles
) implements Serializable {
    public ScreeningRequest {
        idNumbers = idNumbers == null ? List.of() : List.copyOf(idNumbers);
        lineItemTitles = lineItemTitles == null ? List.of() : List.copyOf(lineItemTitles);
        orderValueUsd = orderValueUsd == null ? BigDecimal.ZERO : orderValueUsd;
    }

    public boolean hasCorporateIndicator() {
        if (entityTypeHint != null && entityTypeHint.isCorporate()) {
            return true;
        }
        return companyName != null && !companyName.isBlank();
    }
}
