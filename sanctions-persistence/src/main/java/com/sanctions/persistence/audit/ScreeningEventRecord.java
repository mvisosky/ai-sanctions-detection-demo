package com.sanctions.persistence.audit;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import java.time.Instant;
import java.util.UUID;

/**
 * Immutable persistence record stored in the monthly range-partitioned {@code screening_events} table.
 */
public record ScreeningEventRecord(
        UUID screeningEventId,
        Instant createdAt,
        UUID merchantId,
        ConnectorType connectorType,
        String externalOrderId,
        String fulfillmentOrderId,
        String datasetVersionId,
        String inputPayloadJson,
        double matchScore,
        String matchedEntityId,
        String matchedCanonicalId,
        ScreeningStatus initialStatus,
        boolean sanctionedTerritoryHit,
        String sanctionedTerritoryReason,
        TransshipmentRiskLevel transshipmentRiskLevel,
        String scoreBreakdownJson,
        long stage1LatencyMs,
        long stage2LatencyMs
) {}
