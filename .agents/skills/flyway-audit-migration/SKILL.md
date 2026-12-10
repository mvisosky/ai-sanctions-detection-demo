---
name: flyway-audit-migration
description: >-
  Author and verify PostgreSQL 17 Flyway migrations, monthly range-partitioned immutable audit
  tables, prevent_audit_mutation() triggers, RLS policies, PCD envelope encryption, and Spring
  JdbcClient repositories in sanctions-persistence/. Use whenever changing database schemas or repos.
---

# Flyway & Immutable Audit Database Runbook

All database schema changes live in `sanctions-persistence/src/main/resources/db/migration/` (currently `V001` through `V011`). Audit tables use **Spring `JdbcClient`** (never JPA/Hibernate).

## 1. Migration Numbering & Immutability Rules

1. **Never modify already-committed Flyway migrations** (`V001`–`V011`). Always add a new sequential migration `V012__<descriptive_name>.sql`.
2. **Idempotent Role/DDL Statements:** Guard role creation with `DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = ...) ... END $$;` so local/Testcontainers environments migrate cleanly.
3. **Immutable Audit Tables (`screening_events`, `triage_agent_runs`, `case_dispositions`, `platform_admin_audit_events`):**
   - Attach `BEFORE UPDATE OR DELETE FOR EACH ROW EXECUTE FUNCTION prevent_audit_mutation();` (raises `SQLSTATE 42501`).
   - Execute `REVOKE UPDATE, DELETE, TRUNCATE ON <table> FROM app_runtime_role;`.
   - For monthly range-partitioned audit tables (`PARTITION BY RANGE (created_at)`), include `created_at` in the primary key and every unique constraint, include a `DEFAULT` partition as a safety net, and register the table in `ensure_audit_partitions(months_ahead INT)`.
4. **Operational Tables vs. Audit Tables:** Keep mutable workflow state (`alert_work_queue`, `webhook_outbox`, `rfi_requests`, `merchant_customer_whitelist.invalidated_at`) strictly separate from immutable audit tables. Never hard-delete whitelist entries—invalidate them via `invalidated_at = now()`.

## 2. Multi-Tenant RLS & Encryption Checklist

- Every new merchant-scoped table must include `merchant_id UUID NOT NULL REFERENCES merchants(merchant_id)` and an RLS policy matching `V010`:
  ```sql
  ALTER TABLE <table_name> ENABLE ROW LEVEL SECURITY;
  ALTER TABLE <table_name> FORCE ROW LEVEL SECURITY;
  CREATE POLICY <table_name>_tenant_isolation ON <table_name>
      USING (
          current_setting('app.is_platform_admin', true) = 'true'
          OR merchant_id = NULLIF(current_setting('app.current_merchant_id', true), '')::uuid
      );
  ```
- Bind RLS at the start of every tenant/admin transaction via `RlsSessionBinder` (`bindTenant(merchantId)` or `bindPlatformAdmin()`).
- Encrypt PCD payloads, connector OAuth tokens, and tenant OIDC `client_secret`s using `EnvelopeCryptoService` (`KeyManagementPort` — `LocalDevKeyManagementAdapter` in dev, Cloud KMS via `@Profile("cloud-kms")` in prod).

## 3. Mandatory Verification

Run both crypto unit tests and the live PostgreSQL 17 Testcontainers integration suite inside the devcontainer:

```powershell
docker compose run --rm devcontainer mvn test -B -pl sanctions-persistence -am '-Dsurefire.failIfNoSpecifiedTests=false'
docker compose run --rm devcontainer mvn test -B -pl sanctions-persistence -am '-Dtest=AuditImmutabilityAndPartitionIT' '-Dsurefire.failIfNoSpecifiedTests=false'
```

Confirm all migrations apply cleanly, `UPDATE`/`DELETE` on audit tables throws `SQLSTATE 42501`, `SKIP LOCKED` outbox concurrency works, and RLS blocks cross-tenant reads under `app_runtime_role`.
