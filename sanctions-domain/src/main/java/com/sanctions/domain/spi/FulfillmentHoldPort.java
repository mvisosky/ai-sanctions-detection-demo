package com.sanctions.domain.spi;

import com.sanctions.domain.billing.ConnectorType;
import java.util.UUID;

public interface FulfillmentHoldPort {
    ConnectorType connectorType();
    HoldResult applyHold(HoldCommand command);
    ReleaseHoldResult releaseHold(ReleaseHoldCommand command);

    record HoldCommand(
            UUID merchantId,
            String externalOrderId,
            String fulfillmentOrderId,
            String handle,
            String reasonNotes,
            String reviewDeepLink
    ) {}

    record HoldResult(
            boolean success,
            String externalHoldId,
            String errorMessage
    ) {}

    record ReleaseHoldCommand(
            UUID merchantId,
            String fulfillmentOrderId,
            String externalHoldId,
            String rationale
    ) {}

    record ReleaseHoldResult(
            boolean success,
            String errorMessage
    ) {}
}
