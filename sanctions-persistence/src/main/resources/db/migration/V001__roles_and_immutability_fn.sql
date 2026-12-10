-- V001: Database roles, pgcrypto extension, and append-only audit immutability trigger function

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'app_runtime_role') THEN
        CREATE ROLE app_runtime_role NOLOGIN;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'etl_worker_role') THEN
        CREATE ROLE etl_worker_role NOLOGIN;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'audit_readonly_role') THEN
        CREATE ROLE audit_readonly_role NOLOGIN;
    END IF;
END
$$;

GRANT USAGE ON SCHEMA public TO app_runtime_role, etl_worker_role, audit_readonly_role;

CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE OR REPLACE FUNCTION prevent_audit_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'Compliance audit table %.% is append-only; % operations are forbidden (31 CFR 501.601)',
        TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_OP
        USING ERRCODE = '42501';
END;
$$;
