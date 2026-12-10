-- V002: Tenants (merchants), connector installations, policy configs, billing subscriptions, usage metering

CREATE TABLE merchants (
    merchant_id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name                   TEXT NOT NULL,
    slug                   TEXT NOT NULL UNIQUE,
    onboarding_source      TEXT NOT NULL CHECK (onboarding_source IN ('SHOPIFY_INSTALL', 'SELF_SIGNUP', 'ADMIN_PROVISIONED')),
    tenant_status          TEXT NOT NULL DEFAULT 'TRIAL_ACTIVE' CHECK (tenant_status IN ('TRIAL_ACTIVE', 'ACTIVE', 'SUSPENDED')),
    pricing_tier           TEXT NOT NULL DEFAULT 'SHOPIFY_STARTER' CHECK (pricing_tier IN ('SHOPIFY_STARTER', 'SHOPIFY_GROWTH', 'SHOPIFY_SCALE', 'B2B_PRO', 'B2B_ENTERPRISE')),
    trial_screening_limit  INT NOT NULL DEFAULT 50 CHECK (trial_screening_limit >= 0),
    trial_ends_at          TIMESTAMPTZ,
    sso_enforced           BOOLEAN NOT NULL DEFAULT FALSE,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_merchants_status ON merchants (tenant_status);

CREATE TABLE connector_installations (
    installation_id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id                 UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    connector_type              TEXT NOT NULL,
    external_shop_domain        TEXT,
    encrypted_credentials_json  JSONB,
    webhook_secret_json         JSONB,
    scopes                      TEXT[] NOT NULL DEFAULT '{}',
    status                      TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DISCONNECTED', 'REVOKED')),
    installed_at                TIMESTAMPTZ NOT NULL DEFAULT now(),
    uninstalled_at              TIMESTAMPTZ,
    CONSTRAINT uq_connector_shop UNIQUE (connector_type, external_shop_domain)
);

CREATE INDEX idx_connector_installations_merchant ON connector_installations (merchant_id, connector_type);

CREATE TABLE merchant_policy_configs (
    merchant_id                         UUID PRIMARY KEY REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    match_threshold                     DOUBLE PRECISION NOT NULL DEFAULT 0.88 CHECK (match_threshold > 0.0 AND match_threshold <= 1.0),
    auto_clear_enabled                  BOOLEAN NOT NULL DEFAULT FALSE,
    shadow_mode_enabled                 BOOLEAN NOT NULL DEFAULT TRUE,
    rfi_enabled                         BOOLEAN NOT NULL DEFAULT FALSE,
    max_rfi_attempts                    INT NOT NULL DEFAULT 2 CHECK (max_rfi_attempts >= 0 AND max_rfi_attempts <= 10),
    mandatory_escalation_order_value_usd NUMERIC(14, 2) NOT NULL DEFAULT 10000.00 CHECK (mandatory_escalation_order_value_usd >= 0),
    auto_clear_max_order_value_usd      NUMERIC(14, 2) NOT NULL DEFAULT 2500.00 CHECK (auto_clear_max_order_value_usd >= 0),
    pep_screening_enabled               BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at                          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE billing_subscriptions (
    subscription_id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id              UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    billing_provider         TEXT NOT NULL CHECK (billing_provider IN ('SHOPIFY', 'STRIPE', 'INVOICE', 'TRIAL')),
    external_subscription_id TEXT,
    pricing_tier             TEXT NOT NULL CHECK (pricing_tier IN ('SHOPIFY_STARTER', 'SHOPIFY_GROWTH', 'SHOPIFY_SCALE', 'B2B_PRO', 'B2B_ENTERPRISE')),
    status                   TEXT NOT NULL CHECK (status IN ('TRIALING', 'ACTIVE', 'PAST_DUE', 'CANCELLED', 'FROZEN')),
    current_period_start     TIMESTAMPTZ,
    current_period_end       TIMESTAMPTZ,
    included_screenings      INT NOT NULL DEFAULT 100,
    overage_unit_price_usd   NUMERIC(10, 4) NOT NULL DEFAULT 0.2000,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_billing_subscriptions_merchant ON billing_subscriptions (merchant_id, status);

CREATE TABLE usage_meter_events (
    meter_event_id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id              UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    screening_event_id       UUID NOT NULL,
    connector_type           TEXT NOT NULL,
    billable_units           INT NOT NULL DEFAULT 1 CHECK (billable_units >= 1),
    external_usage_record_id TEXT,
    reported_to_billing_at   TIMESTAMPTZ,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_usage_meter_merchant_event UNIQUE (merchant_id, screening_event_id)
);

CREATE INDEX idx_usage_meter_merchant_created ON usage_meter_events (merchant_id, created_at DESC);

GRANT SELECT, INSERT, UPDATE, DELETE ON merchants, connector_installations, merchant_policy_configs, billing_subscriptions, usage_meter_events TO app_runtime_role;
GRANT SELECT ON merchants, connector_installations, merchant_policy_configs, billing_subscriptions, usage_meter_events TO audit_readonly_role;
