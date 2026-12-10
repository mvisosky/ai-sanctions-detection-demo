-- V004: Sanction dataset versions, entity content hashes (for delta diffing), and OFAC 50% Rule ownership edges

CREATE TABLE sanction_dataset_versions (
    dataset_version_id TEXT PRIMARY KEY,
    index_name         TEXT NOT NULL UNIQUE,
    source_timestamp   TEXT NOT NULL,
    doc_count          BIGINT NOT NULL DEFAULT 0 CHECK (doc_count >= 0),
    status             TEXT NOT NULL CHECK (status IN ('STAGING', 'ACTIVE', 'RETIRED', 'FAILED')),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    activated_at       TIMESTAMPTZ
);

CREATE INDEX idx_sanction_dataset_versions_status ON sanction_dataset_versions (status, created_at DESC);

CREATE TABLE sanction_entity_hashes (
    dataset_version_id TEXT NOT NULL REFERENCES sanction_dataset_versions (dataset_version_id) ON DELETE CASCADE,
    canonical_id       TEXT NOT NULL,
    content_hash       CHAR(64) NOT NULL,
    PRIMARY KEY (dataset_version_id, canonical_id)
);

CREATE INDEX idx_sanction_entity_hashes_canonical ON sanction_entity_hashes (canonical_id);

CREATE TABLE sanction_ownership_edges (
    edge_id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    dataset_version_id   TEXT NOT NULL REFERENCES sanction_dataset_versions (dataset_version_id) ON DELETE CASCADE,
    owner_canonical_id   TEXT NOT NULL,
    asset_canonical_id   TEXT NOT NULL,
    ownership_percentage NUMERIC(6, 3) CHECK (ownership_percentage IS NULL OR (ownership_percentage >= 0 AND ownership_percentage <= 100)),
    relationship_type    TEXT NOT NULL DEFAULT 'OWNERSHIP',
    source_dataset       TEXT,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_sanction_ownership_asset ON sanction_ownership_edges (dataset_version_id, asset_canonical_id);
CREATE INDEX idx_sanction_ownership_owner ON sanction_ownership_edges (dataset_version_id, owner_canonical_id);

GRANT SELECT, INSERT, UPDATE, DELETE ON sanction_dataset_versions, sanction_entity_hashes, sanction_ownership_edges TO etl_worker_role;
GRANT SELECT ON sanction_dataset_versions, sanction_entity_hashes, sanction_ownership_edges TO app_runtime_role, audit_readonly_role;
