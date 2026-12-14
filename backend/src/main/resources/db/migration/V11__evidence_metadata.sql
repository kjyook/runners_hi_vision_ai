-- No image bytes/paths and no metadata TTL inferred from the seven-day raw-photo policy.
-- Lock order: directory -> session -> device/current capture -> evidence mutex -> evidence rows.
CREATE TABLE rhv_evidence_mutex (
    singleton INT NOT NULL PRIMARY KEY,
    CONSTRAINT chk_evidence_singleton CHECK (singleton = 1)
);
INSERT INTO rhv_evidence_mutex (singleton) VALUES (1);
CREATE TABLE rhv_evidence_local (
    binding_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    record_json LONGTEXT NOT NULL,
    CONSTRAINT chk_evidence_local_json CHECK (JSON_VALID(record_json)),
    CONSTRAINT chk_evidence_local_state CHECK (state IN ('pending','stored','permission_required','storage_error','missing','expired','deleting','deleted')),
    INDEX ix_evidence_local_owner (facility_id,student_id,device_id)
);
CREATE TABLE rhv_evidence_asset (
    binding_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    storage_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    record_json LONGTEXT NOT NULL,
    blob_json LONGTEXT NOT NULL,
    UNIQUE KEY uq_evidence_asset_binding (binding_key),
    UNIQUE KEY uq_evidence_asset_storage (storage_key),
    CONSTRAINT chk_evidence_asset_json CHECK (JSON_VALID(record_json) AND JSON_VALID(blob_json)),
    CONSTRAINT chk_evidence_asset_state CHECK (state IN ('available','expired','deleted')),
    INDEX ix_evidence_asset_owner (facility_id,student_id,device_id)
);
CREATE TABLE rhv_evidence_request (
    binding_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    deduplication_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    asset_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    server_retention_ms BIGINT NOT NULL,
    server_policy_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    record_json LONGTEXT NOT NULL,
    UNIQUE KEY uq_evidence_request_dedup (deduplication_key),
    FOREIGN KEY (asset_id) REFERENCES rhv_evidence_asset(asset_id),
    CONSTRAINT chk_evidence_request_json CHECK (JSON_VALID(record_json)),
    CONSTRAINT chk_evidence_request_retention CHECK (server_retention_ms = 604800000),
    CONSTRAINT chk_evidence_request_state CHECK (state IN ('requested','waiting_device','transferring','storing','ready','failed','expired')),
    CONSTRAINT chk_evidence_ready_asset CHECK ((state = 'ready' AND asset_id IS NOT NULL) OR (state <> 'ready' AND asset_id IS NULL)),
    INDEX ix_evidence_request_owner (facility_id,student_id,device_id,request_id)
);
