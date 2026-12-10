-- V011: Multi-tenant Identity, Dynamic OIDC SSO, Verified Domains, Magic Links, API Keys, and Platform Admin Audit Log

CREATE TABLE users (
    user_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email          TEXT NOT NULL UNIQUE,
    display_name   TEXT,
    platform_roles TEXT[] NOT NULL DEFAULT '{}',
    email_verified BOOLEAN NOT NULL DEFAULT FALSE,
    active         BOOLEAN NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_login_at  TIMESTAMPTZ
);

CREATE INDEX idx_users_lower_email ON users (lower(email));

CREATE TABLE tenant_memberships (
    membership_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id       UUID NOT NULL REFERENCES users (user_id) ON DELETE CASCADE,
    merchant_id   UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    roles         TEXT[] NOT NULL DEFAULT '{}',
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_tenant_memberships_user_merchant UNIQUE (user_id, merchant_id)
);

CREATE INDEX idx_tenant_memberships_merchant ON tenant_memberships (merchant_id);

CREATE TABLE tenant_oidc_providers (
    provider_id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id                  UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    registration_id              TEXT NOT NULL UNIQUE,
    display_name                 TEXT NOT NULL,
    issuer_uri                   TEXT NOT NULL,
    client_id                    TEXT NOT NULL,
    encrypted_client_secret_json JSONB,
    group_claim_name             TEXT NOT NULL DEFAULT 'groups',
    group_role_map_json          JSONB NOT NULL DEFAULT '{}'::jsonb,
    enabled                      BOOLEAN NOT NULL DEFAULT TRUE,
    created_at                   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at                   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_tenant_oidc_providers_merchant ON tenant_oidc_providers (merchant_id, enabled);

CREATE TABLE tenant_verified_domains (
    domain_id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id        UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    domain             TEXT NOT NULL UNIQUE,
    verification_token TEXT NOT NULL,
    verified           BOOLEAN NOT NULL DEFAULT FALSE,
    verified_at        TIMESTAMPTZ,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_tenant_verified_domains_lower ON tenant_verified_domains (lower(domain)) WHERE verified = TRUE;

CREATE TABLE auth_magic_links (
    token_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email        TEXT NOT NULL,
    merchant_id  UUID REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    token_sha256 CHAR(64) NOT NULL UNIQUE,
    purpose      TEXT NOT NULL DEFAULT 'LOGIN' CHECK (purpose IN ('LOGIN', 'SIGNUP_VERIFY')),
    expires_at   TIMESTAMPTZ NOT NULL,
    consumed_at  TIMESTAMPTZ,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_auth_magic_links_email_created ON auth_magic_links (lower(email), created_at DESC);

CREATE TABLE tenant_api_keys (
    api_key_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id        UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    name               TEXT NOT NULL,
    key_prefix         TEXT NOT NULL,
    key_sha256         CHAR(64) NOT NULL UNIQUE,
    scopes             TEXT[] NOT NULL DEFAULT '{}',
    created_by_user_id UUID REFERENCES users (user_id) ON DELETE SET NULL,
    last_used_at       TIMESTAMPTZ,
    revoked_at         TIMESTAMPTZ,
    expires_at         TIMESTAMPTZ,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_tenant_api_keys_merchant ON tenant_api_keys (merchant_id, created_at DESC);

-- Append-only Platform Admin Audit Events
CREATE TABLE platform_admin_audit_events (
    audit_event_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_user_id        UUID NOT NULL,
    actor_email          TEXT NOT NULL,
    actor_platform_roles TEXT[] NOT NULL DEFAULT '{}',
    action               TEXT NOT NULL,
    target_merchant_id   UUID,
    target_resource_type TEXT NOT NULL,
    target_resource_id   TEXT,
    details_json         JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_platform_admin_audit_created ON platform_admin_audit_events (created_at DESC);
CREATE INDEX idx_platform_admin_audit_target ON platform_admin_audit_events (target_merchant_id, created_at DESC);

CREATE TRIGGER trg_platform_admin_audit_immutable
    BEFORE UPDATE OR DELETE ON platform_admin_audit_events
    FOR EACH ROW
    EXECUTE FUNCTION prevent_audit_mutation();

REVOKE UPDATE, DELETE, TRUNCATE ON platform_admin_audit_events FROM PUBLIC, app_runtime_role, etl_worker_role, audit_readonly_role;
GRANT SELECT, INSERT ON platform_admin_audit_events TO app_runtime_role;
GRANT SELECT ON platform_admin_audit_events TO audit_readonly_role;

GRANT SELECT, INSERT, UPDATE, DELETE ON users, tenant_memberships, tenant_oidc_providers, tenant_verified_domains, auth_magic_links, tenant_api_keys TO app_runtime_role;
GRANT SELECT ON users, tenant_memberships, tenant_oidc_providers, tenant_verified_domains, tenant_api_keys TO audit_readonly_role;

-- Tenant RLS for identity tables scoped to a merchant
ALTER TABLE tenant_memberships      ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_oidc_providers   ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_verified_domains ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_api_keys         ENABLE ROW LEVEL SECURITY;

CREATE POLICY rls_tenant_memberships_tenant ON tenant_memberships
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_tenant_oidc_providers_tenant ON tenant_oidc_providers
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_tenant_verified_domains_tenant ON tenant_verified_domains
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());

CREATE POLICY rls_tenant_api_keys_tenant ON tenant_api_keys
    USING (is_app_platform_admin() OR merchant_id = current_app_merchant_id())
    WITH CHECK (is_app_platform_admin() OR merchant_id = current_app_merchant_id());
