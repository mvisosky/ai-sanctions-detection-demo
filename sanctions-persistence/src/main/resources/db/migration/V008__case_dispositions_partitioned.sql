-- V008: Monthly range-partitioned immutable case_dispositions audit table

CREATE TABLE case_dispositions (
    disposition_id             UUID NOT NULL,
    created_at                 TIMESTAMPTZ NOT NULL DEFAULT now(),
    screening_event_id         UUID NOT NULL,
    screening_event_created_at TIMESTAMPTZ NOT NULL,
    triage_run_id              UUID,
    merchant_id                UUID NOT NULL REFERENCES merchants (merchant_id),
    actor_type                 TEXT NOT NULL CHECK (actor_type IN ('HUMAN', 'SYSTEM_AUTO_CLEAR', 'SYSTEM_RFI', 'SYSTEM_WHITELIST')),
    actor_id                   TEXT NOT NULL,
    decision                   TEXT NOT NULL CHECK (decision IN ('RELEASE_FALSE_POSITIVE', 'RELEASE_WHITELIST', 'CONFIRM_BLOCK', 'ESCALATE_L2', 'REQUEST_RFI', 'AUTO_CLEAR')),
    rationale                  TEXT NOT NULL CHECK (length(trim(rationale)) >= 10),
    overrode_ai_recommendation BOOLEAN NOT NULL DEFAULT FALSE,
    fulfillment_hold_id        TEXT,
    PRIMARY KEY (created_at, disposition_id),
    FOREIGN KEY (screening_event_created_at, screening_event_id)
        REFERENCES screening_events (created_at, screening_event_id)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_case_dispositions_merchant_created ON case_dispositions (merchant_id, created_at DESC);
CREATE INDEX idx_case_dispositions_screening_event ON case_dispositions (screening_event_id);
CREATE INDEX idx_case_dispositions_disposition_id ON case_dispositions (disposition_id);

CREATE TABLE case_dispositions_default PARTITION OF case_dispositions DEFAULT;

DO $$
DECLARE
    i            INT;
    v_month_utc  TIMESTAMP;
    v_start      TIMESTAMPTZ;
    v_end        TIMESTAMPTZ;
    v_part_name  TEXT;
BEGIN
    FOR i IN -1..3 LOOP
        v_month_utc := date_trunc('month', now() AT TIME ZONE 'UTC') + make_interval(months => i);
        v_start     := v_month_utc AT TIME ZONE 'UTC';
        v_end       := (v_month_utc + INTERVAL '1 month') AT TIME ZONE 'UTC';
        v_part_name := 'case_dispositions_' || to_char(v_month_utc, 'YYYY_MM');

        IF to_regclass(v_part_name) IS NULL THEN
            EXECUTE format(
                'CREATE TABLE %I PARTITION OF case_dispositions FOR VALUES FROM (%L) TO (%L)',
                v_part_name, v_start, v_end
            );
            EXECUTE format(
                'REVOKE UPDATE, DELETE, TRUNCATE ON %I FROM PUBLIC, app_runtime_role, etl_worker_role, audit_readonly_role',
                v_part_name
            );
            EXECUTE format('GRANT SELECT, INSERT ON %I TO app_runtime_role', v_part_name);
            EXECUTE format('GRANT SELECT ON %I TO audit_readonly_role', v_part_name);
        END IF;
    END LOOP;
END
$$;

CREATE TRIGGER trg_case_dispositions_immutable
    BEFORE UPDATE OR DELETE ON case_dispositions
    FOR EACH ROW
    EXECUTE FUNCTION prevent_audit_mutation();

REVOKE UPDATE, DELETE, TRUNCATE ON case_dispositions, case_dispositions_default FROM PUBLIC, app_runtime_role, etl_worker_role, audit_readonly_role;
GRANT SELECT, INSERT ON case_dispositions, case_dispositions_default TO app_runtime_role;
GRANT SELECT ON case_dispositions, case_dispositions_default TO audit_readonly_role;
