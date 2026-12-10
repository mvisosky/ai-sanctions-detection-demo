package com.sanctions.connector.shipping;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * Registry resolving Phase 1/2/3 {@link FulfillmentHoldPort} and {@link WebhookScreeningParser}
 * implementations by {@link ConnectorType}.
 */
public class ShippingConnectorRegistry {

    private final Map<ConnectorType, FulfillmentHoldPort> holdPorts = new EnumMap<>(ConnectorType.class);
    private final Map<ConnectorType, WebhookScreeningParser> parsers = new EnumMap<>(ConnectorType.class);

    public ShippingConnectorRegistry(Collection<FulfillmentHoldPort> holdPorts,
                                     Collection<WebhookScreeningParser> parsers) {
        if (holdPorts != null) {
            for (FulfillmentHoldPort port : holdPorts) {
                this.holdPorts.put(port.connectorType(), port);
            }
        }
        if (parsers != null) {
            for (WebhookScreeningParser parser : parsers) {
                this.parsers.put(parser.connectorType(), parser);
            }
        }
    }

    public Optional<FulfillmentHoldPort> findHoldPort(ConnectorType type) {
        return Optional.ofNullable(holdPorts.get(type));
    }

    public Optional<WebhookScreeningParser> findParser(ConnectorType type) {
        return Optional.ofNullable(parsers.get(type));
    }
}
