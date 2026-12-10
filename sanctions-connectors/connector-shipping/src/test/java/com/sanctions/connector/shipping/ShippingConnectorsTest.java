package com.sanctions.connector.shipping;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import com.sanctions.domain.spi.FulfillmentHoldPort.HoldCommand;
import com.sanctions.domain.spi.FulfillmentHoldPort.HoldResult;
import com.sanctions.domain.spi.FulfillmentHoldPort.ReleaseHoldCommand;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ShippingConnectorsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final UUID MERCHANT_ID = UUID.randomUUID();

    @Test
    void parsesAndHoldsAcrossAllSixPhase2Connectors() {
        ShipStationConnectorAdapter shipStation = new ShipStationConnectorAdapter(MAPPER);
        EasyPostConnectorAdapter easyPost = new EasyPostConnectorAdapter(MAPPER);
        WooCommerceConnectorAdapter wooCommerce = new WooCommerceConnectorAdapter(MAPPER);
        BigCommerceConnectorAdapter bigCommerce = new BigCommerceConnectorAdapter(MAPPER);
        ZapierConnectorAdapter zapier = new ZapierConnectorAdapter(MAPPER);
        MakeConnectorAdapter make = new MakeConnectorAdapter(MAPPER);

        ShippingConnectorRegistry registry = new ShippingConnectorRegistry(
                List.of(shipStation, easyPost, wooCommerce, bigCommerce, zapier, make),
                List.of(shipStation, easyPost, wooCommerce, bigCommerce, zapier, make)
        );

        ScreeningRequest ssReq = registry.findParser(ConnectorType.SHIPSTATION).orElseThrow().parse(MERCHANT_ID, """
                {
                  "orderId": "SS-101",
                  "customerEmail": "ops@trade.example",
                  "orderTotal": "1250.00",
                  "shipTo": {"name": "Viktor Petrov", "company": "Caspian Logistics", "country": "AE", "city": "Dubai"},
                  "items": [{"name": "CNC Spindle"}]
                }
                """);
        assertThat(ssReq.connectorType()).isEqualTo(ConnectorType.SHIPSTATION);
        assertThat(ssReq.partyName()).isEqualTo("Viktor Petrov");
        assertThat(ssReq.companyName()).isEqualTo("Caspian Logistics");
        assertThat(ssReq.shippingCountry()).isEqualTo("AE");
        assertThat(ssReq.orderValueUsd()).isEqualByComparingTo(new BigDecimal("1250.00"));

        ScreeningRequest epReq = easyPost.parse(MERCHANT_ID, """
                {
                  "result": {
                    "id": "shp_123",
                    "to_address": {"name": "Ali Reza", "country": "TR", "city": "Istanbul", "email": "ali@example.com"},
                    "customs_info": {"customs_value": "4500.00", "customs_items": [{"description": "Optical Sensor"}]}
                  }
                }
                """);
        assertThat(epReq.connectorType()).isEqualTo(ConnectorType.EASYPOST);
        assertThat(epReq.externalOrderId()).isEqualTo("shp_123");
        assertThat(epReq.shippingCountry()).isEqualTo("TR");

        ScreeningRequest wcReq = wooCommerce.parse(MERCHANT_ID, """
                {
                  "id": 8842,
                  "total": "799.99",
                  "customer_ip_address": "185.10.20.30",
                  "shipping": {"first_name": "Elena", "last_name": "Kuznetsova", "country": "KZ", "city": "Almaty"},
                  "billing": {"email": "elena@example.com", "country": "KZ"},
                  "line_items": [{"name": "Industrial Router"}]
                }
                """);
        assertThat(wcReq.connectorType()).isEqualTo(ConnectorType.WOOCOMMERCE);
        assertThat(wcReq.partyName()).isEqualTo("Elena Kuznetsova");
        assertThat(wcReq.checkoutIp()).isEqualTo("185.10.20.30");

        ScreeningRequest bcReq = bigCommerce.parse(MERCHANT_ID, """
                {
                  "data": {
                    "id": 9001,
                    "total_inc_tax": "320.00",
                    "billing_address": {"first_name": "Omar", "last_name": "Hassan", "country_iso2": "AE", "email": "omar@example.com"}
                  }
                }
                """);
        assertThat(bcReq.connectorType()).isEqualTo(ConnectorType.BIGCOMMERCE);
        assertThat(bcReq.partyName()).isEqualTo("Omar Hassan");

        ScreeningRequest zapReq = zapier.parse(MERCHANT_ID, """
                {"order_id":"ZAP-1","party_name":"Ivan Sokolov","company_name":"Volga Exports","country":"AM","order_value_usd":"6200.00"}
                """);
        assertThat(zapReq.connectorType()).isEqualTo(ConnectorType.ZAPIER);
        assertThat(zapReq.companyName()).isEqualTo("Volga Exports");

        ScreeningRequest makeReq = make.parse(MERCHANT_ID, """
                {"data":{"orderId":"MK-44","fullName":"Dmitry Orlov","countryCode":"HK","orderValueUsd":"890.50"}}
                """);
        assertThat(makeReq.connectorType()).isEqualTo(ConnectorType.MAKE);
        assertThat(makeReq.partyName()).isEqualTo("Dmitry Orlov");

        for (FulfillmentHoldPort port : List.of(shipStation, easyPost, wooCommerce, bigCommerce, zapier, make)) {
            HoldResult held = port.applyHold(new HoldCommand(
                    MERCHANT_ID, "ORD-1", "FO-1", "sanctions-check-v1", "Sanctions hit", "https://app/cases/1"));
            assertThat(held.success()).isTrue();
            assertThat(held.externalHoldId()).isNotBlank();
            assertThat(port.releaseHold(new ReleaseHoldCommand(
                    MERCHANT_ID, "FO-1", held.externalHoldId(), "False positive verified")).success()).isTrue();
        }
    }
}
