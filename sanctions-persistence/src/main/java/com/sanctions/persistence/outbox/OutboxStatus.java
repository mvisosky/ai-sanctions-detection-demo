package com.sanctions.persistence.outbox;

public enum OutboxStatus {
    PENDING,
    PROCESSING,
    COMPLETED,
    DEAD_LETTER
}
