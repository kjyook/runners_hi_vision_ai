-- Metadata ledger only. Photo retention never deletes these immutable records.
CREATE TABLE rhv_intake_revision (
    singleton TINYINT PRIMARY KEY,
    revision BIGINT NOT NULL,
    CONSTRAINT chk_intake_singleton CHECK (singleton = 1),
    CONSTRAINT chk_intake_revision CHECK (revision BETWEEN 0 AND 9007199254740991)
);
INSERT INTO rhv_intake_revision VALUES (1, 0);

CREATE TABLE rhv_capture (
    capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    received_at_ms BIGINT NOT NULL,
    commit_revision BIGINT NOT NULL,
    record_json JSON NOT NULL,
    payload_capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.submission.captureId'))) STORED,
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    CONSTRAINT chk_capture_commit CHECK (commit_revision BETWEEN 1 AND 9007199254740991),
    INDEX ix_capture_scope (facility_id, student_id, capture_id),
    INDEX ix_capture_payload_identity (payload_capture_id),
    INDEX ix_capture_receipt (received_at_ms, commit_revision)
);
-- One namespace prevents alias/canonical ID collision. No capture FK: analysis may arrive first.
CREATE TABLE rhv_observation_key (
    observation_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    key_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    CONSTRAINT chk_observation_key_kind CHECK (key_kind IN ('canonical', 'alias')),
    INDEX ix_observation_key_capture (capture_id)
);
CREATE TABLE rhv_observation (
    observation_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    analysis_revision BIGINT NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    received_at_ms BIGINT NOT NULL,
    commit_revision BIGINT NOT NULL,
    record_json JSON NOT NULL,
    payload_capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.revision.submission.captureId'))) STORED,
    payload_observation_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.revision.submission.observationId'))) STORED,
    latest_state_revision BIGINT NOT NULL,
    latest_state_order BIGINT NOT NULL,
    state_count BIGINT NOT NULL,
    FOREIGN KEY (observation_id) REFERENCES rhv_observation_key(observation_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    UNIQUE KEY uq_observation_revision (capture_id, analysis_revision),
    CONSTRAINT chk_observation_analysis CHECK (analysis_revision BETWEEN 1 AND 9007199254740991),
    CONSTRAINT chk_observation_commit CHECK (commit_revision BETWEEN 1 AND 9007199254740991),
    CONSTRAINT chk_observation_state_anchor CHECK (latest_state_revision BETWEEN commit_revision AND 9007199254740991 AND latest_state_order >= 1 AND state_count >= 0),
    INDEX ix_observation_scope (facility_id, student_id, capture_id),
    INDEX ix_observation_payload_capture (payload_capture_id),
    INDEX ix_observation_payload_identity (payload_observation_id),
    INDEX ix_observation_receipt (received_at_ms, commit_revision)
);
CREATE TABLE rhv_observation_alias (
    alias_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    canonical_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    commit_revision BIGINT NOT NULL,
    FOREIGN KEY (alias_id) REFERENCES rhv_observation_key(observation_id),
    FOREIGN KEY (canonical_id) REFERENCES rhv_observation(observation_id),
    CONSTRAINT chk_observation_alias_identity CHECK (alias_id <> canonical_id),
    CONSTRAINT chk_observation_alias_commit CHECK (commit_revision BETWEEN 1 AND 9007199254740991),
    INDEX ix_observation_alias_canonical (canonical_id)
);
CREATE TABLE rhv_observation_state (
    observation_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    commit_revision BIGINT NOT NULL,
    transition_order BIGINT NOT NULL,
    effective_at_ms BIGINT NOT NULL,
    capture_link VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_received_at_ms BIGINT NULL,
    PRIMARY KEY (observation_id, commit_revision, transition_order),
    FOREIGN KEY (observation_id) REFERENCES rhv_observation(observation_id),
    CONSTRAINT chk_observation_state_commit CHECK (commit_revision BETWEEN 1 AND 9007199254740991 AND transition_order >= 1),
    CONSTRAINT chk_observation_state_link CHECK ((capture_link = 'linked' AND capture_received_at_ms IS NOT NULL) OR (capture_link IN ('pending_capture', 'scope_conflict') AND capture_received_at_ms IS NULL)),
    INDEX ix_observation_state_cutoff (observation_id, effective_at_ms, commit_revision)
);
-- Reuse V6 event payload/identity tables; only generic producer commit provenance is added.
CREATE TABLE rhv_intake_event_commit (
    event_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_revision BIGINT NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    commit_revision BIGINT NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (event_id, event_revision),
    FOREIGN KEY (event_id, event_revision) REFERENCES rhv_session_event_revision(event_id, event_revision),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    CONSTRAINT chk_intake_event_commit CHECK (commit_revision BETWEEN 1 AND 9007199254740991),
    INDEX ix_intake_event_session (session_id, event_id)
);
