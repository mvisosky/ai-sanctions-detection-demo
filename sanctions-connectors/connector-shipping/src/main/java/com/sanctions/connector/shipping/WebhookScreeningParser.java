package com.sanctions.connector.shipping;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.ScreeningRequest;
import java.util.UUID;

/**
 * Common SPI for mapping inbound connector webhook JSON payloads to canonical {@link ScreeningRequest} records.
 */
public interface WebhookScreeningParser {
    ConnectorType connectorType();
    ScreeningRequest parse(UUID merchantId, String rawPayloadJson);
}
