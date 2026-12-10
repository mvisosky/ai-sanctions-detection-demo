-- V010: Audit partition management function and PostgreSQL Row-Level Security (RLS) policies

CREATE OR REPLACE FUNCTION ensure_audit_partitions(months_ahead INT)
RETURNS INT
LANGUAGE plpgsql
AS $$
DECLARE
    v_tables     TEXT[] := ARRAY['screening_events', 'triage_agent_runs', 'case_dispositions'];
    v_table      TEXT;
    i            INT;
    v_month_utc  TIMESTAMP;
    v_start      TIMESTAMPTZ;
    v_end        TIMESTAMPTZ;
    v_part_name  TEXT;
    v_created    INT := 0;
BEGIN
    IF months_ahead < 0 THEN
        RAISE EXCEPTION 'months_ahead must be >= 0, got %', months_ahead;
    END IF;

    FOREACH v_table IN ARRAY v_tables LOOP
        FOR i IN 0..months_ahead LOOP
            v_month_utc := date_trunc('month', now() AT TIME ZONE 'UTC') + make_interval(months => i);
            v_start     := v_month_utc AT TIME ZONE 'UTC';
            v_end       := (v_month_utc + INTERVAL '1 month') AT TIME ZONE 'UTC';
            v_part_name := v_table || '_' || to_char(v_month_utc, 'YYYY_MM');

            IF to_regclass(v_part_name) IS NULL THEN
                EXECUTE format(
                    'CREATE TABLE %I PARTITION OF %I FOR VALUES FROM (%L) TO (%L)',
                    v_part_name, v_table, v_start, v_end
                );
                EXECUTE format(
                    'REVOKE UPDATE, DELETE, TRUNCATE ON %I FROM PUBLIC, app_runtime_role, etl_worker_role, audit_readonly_role',
                    v_part_name
                );
                EXECUTE format(
                    'GRANT SELECT, INSERT ON %I TO app_runtime_role',
                    v_part_name
                );
                EXECUTE format(
                    'GRANT SELECT ON %I TO audit_readonly_role',
                    v_part_name
                );
                v_created := v_created + 1;
            END IF;
        END LOOP;
    END LOOP;

    RETURN v_created;
END;
$$;

-- Pre-create 6 months ahead across all 3 partitioned audit tables
SELECT ensure_audit_partitions(6);

-- Session-scoped RLS helper functions reading transaction-local PostgreSQL GUCs
CREATE OR REPLACE FUNCTION current_app_merchant_id()
RETURNS UUID
LANGUAGE sql
STABLE
AS $$
    SELECT NULLIF(current_setting('app.current_merchant_id', true), '')::UUID;
$$;

CREATE OR REPLACE FUNCTION is_app_platform_admin()
RETURNS BOOLEAN
LANGUAGE sql
STABLE
AS $$
    SELECT COALESCE(NULLIF(current_setting('app.is_platform_admin', true), ''), 'false')::BOOLEAN;
$$;

-- Enable Row-Level Security on tenant-scoped operational and compliance tables
ALTER TABLE connector_installations     ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_policy_configs     ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_subscriptions       ENABLE ROW LEVEL SECURITY;
ALTER TABLE usage_meter_events          ENABLE ROW LEVEL SECURITY;
ALTER TABLE webhook_outbox              ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_customer_whitelist ENABLE ROW LEVEL SECURITY;
ALTER TABLE screening_events            ENABLE ROW LEVEL SECURITY;
ALTER TABLE triage_agent_runs           ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_dispositions           ENABLE ROW LEVEL SECURITY;
ALTER TABLE alert_work_queue            ENABLE ROW LEVEL SECURITY;
ALTER TABLE rfi_requests                ENABLE ROW LEVEL SECURITY;

CREATE POLICY rls_connector_installations_tenant ON connector_installations
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_merchant_policy_configs_tenant ON merchant_policy_configs
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_billing_subscriptions_tenant ON billing_subscriptions
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_usage_meter_events_tenant ON usage_meter_events
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_webhook_outbox_tenant ON webhook_outbox
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_merchant_whitelist_tenant ON merchant_customer_whitelist
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_screening_events_tenant ON screening_events
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_triage_agent_runs_tenant ON triage_agent_runs
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_case_dispositions_tenant ON case_dispositions
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_alert_work_queue_tenant ON alert_work_queue
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_rfi_requests_tenant ON rfi_requests
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());
