-- V005: Merchant customer whitelist with active uniqueness and dataset-version delta invalidation

CREATE TABLE merchant_customer_whitelist (
    whitelist_id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id             UUID NOT NULL REFERENCES merchants (merchant_id) ON DELETE CASCADE,
    party_fingerprint_hash  CHAR(64) NOT NULL,
    matched_canonical_id    TEXT NOT NULL,
    dataset_version_id      TEXT NOT NULL,
    approved_disposition_id UUID NOT NULL,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    invalidated_at          TIMESTAMPTZ,
    invalidation_reason     TEXT
);

-- At most one active whitelist entry per (merchant, party fingerprint, sanctioned entity)
CREATE UNIQUE INDEX uq_merchant_whitelist_active
    ON merchant_customer_whitelist (merchant_id, party_fingerprint_hash, matched_canonical_id)
    WHERE invalidated_at IS NULL;

-- Fast batch invalidation when sanctions dataset deltas modify canonical_ids
CREATE INDEX idx_merchant_whitelist_active_canonical
    ON merchant_customer_whitelist (matched_canonical_id)
    WHERE invalidated_at IS NULL;

CREATE INDEX idx_merchant_whitelist_merchant_created
    ON merchant_customer_whitelist (merchant_id, created_at DESC);

GRANT SELECT, INSERT, UPDATE ON merchant_customer_whitelist TO app_runtime_role, etl_worker_role;
GRANT SELECT ON merchant_customer_whitelist TO audit_readonly_role;
