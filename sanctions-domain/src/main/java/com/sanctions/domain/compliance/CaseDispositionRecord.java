package com.sanctions.domain.compliance;

import java.time.Instant;
import java.util.UUID;

public record CaseDispositionRecord(
        UUID dispositionId,
        UUID screeningEventId,
        Instant screeningEventCreatedAt,
        UUID triageRunId,
        UUID merchantId,
        ActorType actorType,
        String actorId,
        DispositionDecision decision,
        String rationale,
        boolean overrodeAiRecommendation,
        String fulfillmentHoldId,
        Instant createdAt
) {}
