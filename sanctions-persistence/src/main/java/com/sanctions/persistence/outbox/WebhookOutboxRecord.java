package com.sanctions.persistence.outbox;

import com.sanctions.domain.billing.ConnectorType;
import java.time.Instant;
import java.util.UUID;

/**
 * Persistence record for rows in {@code webhook_outbox}.
 */
public record WebhookOutboxRecord(
        UUID outboxId,
        UUID merchantId,
        ConnectorType connectorType,
        String externalWebhookId,
        String topic,
        String payloadEnvelopeJson,
        OutboxStatus status,
        int retryCount,
        int maxRetries,
        Instant nextAttemptAt,
        Instant lockedAt,
        String lockedBy,
        Instant completedAt,
        String lastError,
        Instant createdAt
) {}
