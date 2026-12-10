-- V007: Monthly range-partitioned immutable triage_agent_runs audit table

CREATE TABLE triage_agent_runs (
    triage_run_id                UUID NOT NULL,
    created_at                   TIMESTAMPTZ NOT NULL DEFAULT now(),
    screening_event_id           UUID NOT NULL,
    screening_event_created_at   TIMESTAMPTZ NOT NULL,
    merchant_id                  UUID NOT NULL REFERENCES merchants (merchant_id),
    model_provider               TEXT NOT NULL,
    model_version                TEXT NOT NULL,
    system_prompt_sha256         CHAR(64) NOT NULL,
    tool_ledger                  JSONB NOT NULL DEFAULT '[]'::jsonb,
    raw_disposition_memo         JSONB,
    citation_verification_valid  BOOLEAN NOT NULL,
    citation_verification_errors JSONB NOT NULL DEFAULT '[]'::jsonb,
    policy_config_snapshot       JSONB NOT NULL,
    policy_decision              JSONB NOT NULL,
    target_state                 TEXT NOT NULL,
    triggered_rule_ids           TEXT[] NOT NULL DEFAULT '{}',
    PRIMARY KEY (created_at, triage_run_id),
    FOREIGN KEY (screening_event_created_at, screening_event_id)
        REFERENCES screening_events (created_at, screening_event_id)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_triage_runs_merchant_created ON triage_agent_runs (merchant_id, created_at DESC);
CREATE INDEX idx_triage_runs_screening_event ON triage_agent_runs (screening_event_id);
CREATE INDEX idx_triage_runs_run_id ON triage_agent_runs (triage_run_id);

CREATE TABLE triage_agent_runs_default PARTITION OF triage_agent_runs DEFAULT;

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
        v_part_name := 'triage_agent_runs_' || to_char(v_month_utc, 'YYYY_MM');

        IF to_regclass(v_part_name) IS NULL THEN
            EXECUTE format(
                'CREATE TABLE %I PARTITION OF triage_agent_runs FOR VALUES FROM (%L) TO (%L)',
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

CREATE TRIGGER trg_triage_agent_runs_immutable
    BEFORE UPDATE OR DELETE ON triage_agent_runs
    FOR EACH ROW
    EXECUTE FUNCTION prevent_audit_mutation();

REVOKE UPDATE, DELETE, TRUNCATE ON triage_agent_runs, triage_agent_runs_default FROM PUBLIC, app_runtime_role, etl_worker_role, audit_readonly_role;
GRANT SELECT, INSERT ON triage_agent_runs, triage_agent_runs_default TO app_runtime_role;
GRANT SELECT ON triage_agent_runs, triage_agent_runs_default TO audit_readonly_role;
