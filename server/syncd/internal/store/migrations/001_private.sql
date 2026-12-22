-- VaultKeep Plan B (PRIVATE_SYNC_V1) minimal schema with clean C multi-tenant boundaries
CREATE TABLE IF NOT EXISTS server_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS workspaces (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS principals (
    id TEXT PRIMARY KEY,
    workspace_id TEXT NOT NULL REFERENCES workspaces(id),
    role TEXT NOT NULL,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY,
    workspace_id TEXT NOT NULL REFERENCES workspaces(id),
    principal_id TEXT NOT NULL REFERENCES principals(id),
    name TEXT NOT NULL,
    platform TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    created_at INTEGER NOT NULL,
    last_seen_at INTEGER NOT NULL,
    revoked_at INTEGER
);

CREATE TABLE IF NOT EXISTS grants (
    device_id TEXT NOT NULL REFERENCES devices(id),
    workspace_id TEXT NOT NULL REFERENCES workspaces(id),
    scope TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY (device_id, workspace_id)
);

CREATE TABLE IF NOT EXISTS pairings (
    invite_hash TEXT PRIMARY KEY,
    workspace_id TEXT NOT NULL REFERENCES workspaces(id),
    created_by_device TEXT NOT NULL,
    device_hint TEXT NOT NULL,
    vault_id_hint TEXT NOT NULL,
    grant_manage INTEGER NOT NULL DEFAULT 0,
    expires_at INTEGER NOT NULL,
    consumed_at INTEGER,
    consumed_by_device TEXT
);

CREATE TABLE IF NOT EXISTS vaults (
    workspace_id TEXT NOT NULL REFERENCES workspaces(id),
    vault_id TEXT NOT NULL,
    current_version INTEGER NOT NULL DEFAULT 0,
    current_etag TEXT NOT NULL DEFAULT '',
    current_sha256 TEXT NOT NULL DEFAULT '',
    current_size INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL,
    deleted_at INTEGER,
    PRIMARY KEY (workspace_id, vault_id)
);

CREATE TABLE IF NOT EXISTS versions (
    workspace_id TEXT NOT NULL,
    vault_id TEXT NOT NULL,
    version INTEGER NOT NULL,
    etag TEXT NOT NULL,
    blob_sha256 TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    device_id TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY (workspace_id, vault_id, version),
    FOREIGN KEY (workspace_id, vault_id) REFERENCES vaults(workspace_id, vault_id)
);

CREATE TABLE IF NOT EXISTS receipts (
    device_id TEXT NOT NULL,
    vault_id TEXT NOT NULL,
    idempotency_key TEXT NOT NULL,
    request_sha256 TEXT NOT NULL,
    status_code INTEGER NOT NULL,
    response_json TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY (device_id, vault_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS device_vault_acks (
    workspace_id TEXT NOT NULL,
    vault_id TEXT NOT NULL,
    device_id TEXT NOT NULL REFERENCES devices(id),
    acked_version INTEGER NOT NULL DEFAULT 0,
    acked_etag TEXT NOT NULL DEFAULT '',
    acked_at INTEGER NOT NULL,
    PRIMARY KEY (workspace_id, vault_id, device_id)
);

CREATE INDEX IF NOT EXISTS idx_devices_workspace ON devices(workspace_id);
CREATE INDEX IF NOT EXISTS idx_versions_blob ON versions(blob_sha256);
CREATE INDEX IF NOT EXISTS idx_pairings_expires ON pairings(expires_at);
CREATE INDEX IF NOT EXISTS idx_acks_vault ON device_vault_acks(workspace_id, vault_id);
