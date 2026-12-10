-- V009: Operational workflow state (mutable work queue, RFI tracking, delta re-screening jobs)

CREATE TABLE alert_work_queue (
    alert_id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id                UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    screening_event_id         UUID NOT NULL,
    screening_event_created_at TIMESTAMPTZ NOT NULL,
    latest_triage_run_id       UUID,
    external_order_id          TEXT,
    fulfillment_order_id       TEXT,
    fulfillment_hold_id        TEXT,
    matched_canonical_id       TEXT,
    match_score                DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    status                     TEXT NOT NULL DEFAULT 'OPEN',
    priority                   TEXT NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('CRITICAL', 'HIGH', 'NORMAL', 'LOW')),
    assigned_to_user_id        UUID,
    ai_recommended_action      TEXT,
    ai_confidence_score        DOUBLE PRECISION,
    summary_json               JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at                 TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at                 TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at                TIMESTAMPTZ,
    CONSTRAINT uq_alert_work_queue_merchant_event UNIQUE (merchant_id, screening_event_id)
);

CREATE INDEX idx_alert_work_queue_merchant_status ON alert_work_queue (merchant_id, status, created_at DESC);
CREATE INDEX idx_alert_work_queue_assigned ON alert_work_queue (assigned_to_user_id, status);

CREATE TABLE rfi_requests (
    rfi_id                         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id                    UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    alert_id                       UUID NOT NULL REFERENCES alert_work_queue (alert_id) ON DELETE CASCADE,
    screening_event_id             UUID NOT NULL,
    attempt_number                 INT NOT NULL DEFAULT 1 CHECK (attempt_number >= 1),
    requested_fields               TEXT[] NOT NULL DEFAULT '{}',
    recipient_email_envelope_json  JSONB,
    status                         TEXT NOT NULL DEFAULT 'SENT' CHECK (status IN ('SENT', 'RESPONDED', 'EXPIRED', 'CANCELLED')),
    response_payload_envelope_json JSONB,
    sent_at                        TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at                     TIMESTAMPTZ NOT NULL,
    responded_at                   TIMESTAMPTZ
);

CREATE INDEX idx_rfi_requests_merchant_alert ON rfi_requests (merchant_id, alert_id, attempt_number DESC);
CREATE INDEX idx_rfi_requests_status_expires ON rfi_requests (status, expires_at) WHERE status = 'SENT';

CREATE TABLE delta_rescreening_jobs (
    job_id                       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    from_dataset_version_id      TEXT NOT NULL,
    to_dataset_version_id        TEXT NOT NULL,
    changed_canonical_ids_count  INT NOT NULL DEFAULT 0,
    invalidated_whitelists_count INT NOT NULL DEFAULT 0,
    rescreened_orders_count      INT NOT NULL DEFAULT 0,
    status                       TEXT NOT NULL DEFAULT 'RUNNING' CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    error_message                TEXT,
    started_at                   TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at                 TIMESTAMPTZ
);

CREATE INDEX idx_delta_rescreening_jobs_started ON delta_rescreening_jobs (started_at DESC);

GRANT SELECT, INSERT, UPDATE, DELETE ON alert_work_queue, rfi_requests TO app_runtime_role;
GRANT SELECT, INSERT, UPDATE ON delta_rescreening_jobs TO etl_worker_role, app_runtime_role;
GRANT SELECT ON alert_work_queue, rfi_requests, delta_rescreening_jobs TO audit_readonly_role;
