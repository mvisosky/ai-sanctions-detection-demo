-- V006: Monthly range-partitioned immutable screening_events audit table (10-year OFAC retention)

CREATE TABLE screening_events (
    screening_event_id          UUID NOT NULL,
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT now(),
    merchant_id                 UUID NOT NULL REFERENCES merchants (merchant_id),
    connector_type              TEXT NOT NULL,
    external_order_id           TEXT,
    fulfillment_order_id        TEXT,
    dataset_version_id          TEXT NOT NULL,
    input_payload_json          JSONB NOT NULL,
    match_score                 DOUBLE PRECISION NOT NULL CHECK (match_score >= 0.0 AND match_score <= 1.0),
    matched_entity_id           TEXT,
    matched_canonical_id        TEXT,
    initial_status              TEXT NOT NULL,
    sanctioned_territory_hit    BOOLEAN NOT NULL DEFAULT FALSE,
    sanctioned_territory_reason TEXT,
    transshipment_risk_level    TEXT NOT NULL DEFAULT 'LOW',
    score_breakdown_json        JSONB NOT NULL DEFAULT '{}'::jsonb,
    stage1_latency_ms           BIGINT NOT NULL DEFAULT 0,
    stage2_latency_ms           BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (created_at, screening_event_id)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_screening_events_merchant_created ON screening_events (merchant_id, created_at DESC);
CREATE INDEX idx_screening_events_event_id ON screening_events (screening_event_id);
CREATE INDEX idx_screening_events_merchant_order ON screening_events (merchant_id, external_order_id);

CREATE TABLE screening_events_default PARTITION OF screening_events DEFAULT;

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
        v_part_name := 'screening_events_' || to_char(v_month_utc, 'YYYY_MM');

        IF to_regclass(v_part_name) IS NULL THEN
            EXECUTE format(
                'CREATE TABLE %I PARTITION OF screening_events FOR VALUES FROM (%L) TO (%L)',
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

CREATE TRIGGER trg_screening_events_immutable
    BEFORE UPDATE OR DELETE ON screening_events
    FOR EACH ROW
    EXECUTE FUNCTION prevent_audit_mutation();

REVOKE UPDATE, DELETE, TRUNCATE ON screening_events, screening_events_default FROM PUBLIC, app_runtime_role, etl_worker_role, audit_readonly_role;
GRANT SELECT, INSERT ON screening_events, screening_events_default TO app_runtime_role;
GRANT SELECT ON screening_events, screening_events_default TO audit_readonly_role;
