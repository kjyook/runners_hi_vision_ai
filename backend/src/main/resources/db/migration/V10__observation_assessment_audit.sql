-- Immutable metadata provenance, independent of seven-day raw/evidence photo expiration.
-- Existing records are explicitly legacy; they are never reassessed or silently promoted.
CREATE TABLE rhv_assessment_legacy_boundary (
    singleton TINYINT PRIMARY KEY,
    legacy_max_revision BIGINT NOT NULL,
    CONSTRAINT chk_assessment_boundary_singleton CHECK (singleton=1),
    CONSTRAINT chk_assessment_boundary_revision CHECK (legacy_max_revision BETWEEN 0 AND 9007199254740991)
);
INSERT INTO rhv_assessment_legacy_boundary(singleton,legacy_max_revision)
    SELECT singleton,revision FROM rhv_intake_revision WHERE singleton=1;

CREATE TABLE rhv_capture_assessment_audit (
    capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assessed_at_ms BIGINT NOT NULL,
    assessment_policy_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    known_capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    known_clock_sync_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    record_json JSON NOT NULL,
    payload_capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.capture.submission.captureId'))) STORED,
    payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.accountId'))) STORED,
    FOREIGN KEY (capture_id) REFERENCES rhv_capture(capture_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id,facility_id) REFERENCES rhv_student(student_id,facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    FOREIGN KEY (known_capture_stream_id) REFERENCES rhv_capture_stream_binding(capture_stream_id),
    FOREIGN KEY (known_clock_sync_id) REFERENCES rhv_capture_clock_receipt(clock_sync_id),
    CONSTRAINT chk_capture_assessment_clock_reference CHECK (known_clock_sync_id IS NULL OR known_capture_stream_id IS NOT NULL),
    INDEX ix_capture_assessment_payload (payload_capture_id),
    INDEX ix_capture_assessment_owner (payload_account_id,capture_id),
    INDEX ix_capture_assessment_scope (facility_id,student_id,assessed_at_ms)
);

CREATE TABLE rhv_observation_assessment_audit (
    observation_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assessed_at_ms BIGINT NOT NULL,
    assessment_policy_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    model_registry_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    record_json JSON NOT NULL,
    payload_observation_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.revision.submission.observationId'))) STORED,
    payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.accountId'))) STORED,
    FOREIGN KEY (observation_id) REFERENCES rhv_observation(observation_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id,facility_id) REFERENCES rhv_student(student_id,facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    INDEX ix_observation_assessment_payload (payload_observation_id),
    INDEX ix_observation_assessment_owner (payload_account_id,observation_id),
    INDEX ix_observation_assessment_scope (facility_id,student_id,assessed_at_ms)
);
