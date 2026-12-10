-- V003: Transactional webhook outbox with idempotency and FOR UPDATE SKIP LOCKED polling support

CREATE TABLE webhook_outbox (
    outbox_id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id            UUID REFERENCES merchants (merchant_id) ON DELETE SET NULL,
    connector_type         TEXT NOT NULL,
    external_webhook_id    TEXT NOT NULL,
    topic                  TEXT NOT NULL,
    payload_envelope_json  JSONB NOT NULL,
    status                 TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'DEAD_LETTER')),
    retry_count            INT NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    max_retries            INT NOT NULL DEFAULT 5 CHECK (max_retries >= 1),
    next_attempt_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_at              TIMESTAMPTZ,
    locked_by              TEXT,
    completed_at           TIMESTAMPTZ,
    last_error             TEXT,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_webhook_outbox_idempotency UNIQUE (connector_type, external_webhook_id)
);

-- Optimized partial index for SKIP LOCKED worker polling
CREATE INDEX idx_webhook_outbox_pending_poll
    ON webhook_outbox (next_attempt_at, created_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_webhook_outbox_status_created
    ON webhook_outbox (status, created_at DESC);

CREATE INDEX idx_webhook_outbox_merchant
    ON webhook_outbox (merchant_id, created_at DESC);

GRANT SELECT, INSERT, UPDATE, DELETE ON webhook_outbox TO app_runtime_role;
GRANT SELECT ON webhook_outbox TO audit_readonly_role;
