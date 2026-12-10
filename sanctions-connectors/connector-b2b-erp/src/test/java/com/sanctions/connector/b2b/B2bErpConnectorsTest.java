package com.sanctions.connector.b2b;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.spi.FulfillmentHoldPort.HoldCommand;
import com.sanctions.domain.spi.FulfillmentHoldPort.HoldResult;
import com.sanctions.domain.spi.FulfillmentHoldPort.ReleaseHoldCommand;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class B2bErpConnectorsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final UUID MERCHANT_ID = UUID.randomUUID();

    @Test
    void mapsAndHoldsNetSuiteSalesforceAndHubSpotRecords() {
        NetSuiteConnectorAdapter ns = new NetSuiteConnectorAdapter(MAPPER);
        SalesforceConnectorAdapter sf = new SalesforceConnectorAdapter(MAPPER);
        HubSpotConnectorAdapter hs = new HubSpotConnectorAdapter(MAPPER);

        ScreeningRequest nsReq = ns.mapSuiteTalkPayload(MERCHANT_ID, """
                {
                  "tranId": "SO-9941",
                  "entity": {"companyName": "Eurasia Turbines GmbH", "refName": "Hans Mueller"},
                  "shippingAddress": {"country": "DE", "city": "Hamburg"},
                  "vatRegNumber": "DE123456789",
                  "total": "48500.00"
                }
                """);
        assertThat(nsReq.connectorType()).isEqualTo(ConnectorType.NETSUITE);
        assertThat(nsReq.companyName()).isEqualTo("Eurasia Turbines GmbH");
        assertThat(nsReq.idNumbers()).containsExactly("DE123456789");
        assertThat(nsReq.orderValueUsd()).isEqualByComparingTo(new BigDecimal("48500.00"));

        ScreeningRequest sfReq = sf.mapAccountOrOpportunity(MERCHANT_ID, """
                {
                  "Id": "006xx000001abc",
                  "AccountName": "Baltic Maritime Chartering Ltd",
                  "ShippingCountryCode": "TR",
                  "LEI__c": "5493001KJTIIGC8Y1R12",
                  "Amount": "125000.00"
                }
                """);
        assertThat(sfReq.connectorType()).isEqualTo(ConnectorType.SALESFORCE);
        assertThat(sfReq.idNumbers()).containsExactly("5493001KJTIIGC8Y1R12");

        ScreeningRequest hsReq = hs.mapCompanyOrDeal(MERCHANT_ID, """
                {
                  "id": "deal-772",
                  "properties": {
                    "name": "Orient Freight Co",
                    "country": "AE",
                    "amount": "19000.00"
                  }
                }
                """);
        assertThat(hsReq.connectorType()).isEqualTo(ConnectorType.HUBSPOT);
        assertThat(hsReq.companyName()).isEqualTo("Orient Freight Co");

        for (var port : java.util.List.of(ns, sf, hs)) {
            HoldResult held = port.applyHold(new HoldCommand(MERCHANT_ID, "EXT-1", "EXT-1",
                    "sanctions-check-v1", "B2B compliance hold", "https://app/cases/1"));
            assertThat(held.success()).isTrue();
            assertThat(port.releaseHold(new ReleaseHoldCommand(MERCHANT_ID, "EXT-1",
                    held.externalHoldId(), "Cleared by L2")).success()).isTrue();
        }
    }
}
