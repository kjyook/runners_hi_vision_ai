-- Clock protocol metadata only. Photo expiration never deletes its causal evidence.
CREATE TABLE rhv_capture_clock_challenge (
    challenge_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_clock_generation VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    binding_revision VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    policy_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    nonce_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    server_received_at_ms BIGINT NOT NULL,
    server_sent_at_ms BIGINT NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    consumed_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    consumed_at_ms BIGINT NULL,
    record_json JSON NOT NULL,
    payload_challenge_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.challenge.challengeId'))) STORED,
    payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.accountId'))) STORED,
    payload_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.request.requestId'))) STORED,
    UNIQUE KEY uq_capture_clock_probe_request (account_id,request_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (capture_stream_id) REFERENCES rhv_capture_stream_binding(capture_stream_id),
    FOREIGN KEY (student_id,facility_id) REFERENCES rhv_student(student_id,facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    CONSTRAINT chk_capture_clock_challenge_time CHECK (server_received_at_ms<=server_sent_at_ms AND server_sent_at_ms<expires_at_ms),
    CONSTRAINT chk_capture_clock_consumption CHECK ((consumed_request_id IS NULL AND consumed_at_ms IS NULL) OR (consumed_request_id IS NOT NULL AND consumed_at_ms IS NOT NULL AND consumed_at_ms>=server_sent_at_ms)),
    INDEX ix_clock_challenge_stream (capture_stream_id,expires_at_ms),
    INDEX ix_clock_challenge_consumed (account_id,consumed_request_id),
    INDEX ix_clock_challenge_payload_id (payload_challenge_id),
    INDEX ix_clock_challenge_payload_request (payload_account_id,payload_request_id)
);

-- A matching first commit consumes the challenge even if its terminal outcome has no profile.
-- The challenge's separate scalar anchor detects deletion of an otherwise valid terminal receipt.
CREATE TABLE rhv_capture_clock_receipt (
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    challenge_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    binding_revision VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    policy_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    outcome VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assessed_at_ms BIGINT NOT NULL,
    binding_end_at_assessment_ms BIGINT NOT NULL,
    clock_sync_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL UNIQUE,
    base_at_ms BIGINT NULL,
    uncertainty_ms BIGINT NULL,
    valid_from_ms BIGINT NULL,
    valid_until_ms BIGINT NULL,
    received_mono_ms DOUBLE NULL,
    max_drift_ppm DOUBLE NULL,
    record_json JSON NOT NULL,
    payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.accountId'))) STORED,
    payload_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.request.requestId'))) STORED,
    payload_challenge_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.request.challengeId'))) STORED,
    payload_clock_sync_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.measurement.clockSyncId'))) STORED,
    PRIMARY KEY (account_id,request_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (challenge_id) REFERENCES rhv_capture_clock_challenge(challenge_id),
    FOREIGN KEY (capture_stream_id) REFERENCES rhv_capture_stream_binding(capture_stream_id),
    FOREIGN KEY (student_id,facility_id) REFERENCES rhv_student(student_id,facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    CONSTRAINT chk_capture_clock_outcome CHECK (outcome IN ('recorded','invalid_measurement','stream_inactive')),
    CONSTRAINT chk_capture_clock_profile CHECK (
        (outcome='recorded' AND clock_sync_id IS NOT NULL AND base_at_ms IS NOT NULL AND uncertainty_ms IS NOT NULL
            AND valid_from_ms IS NOT NULL AND valid_until_ms IS NOT NULL AND received_mono_ms IS NOT NULL AND max_drift_ppm IS NOT NULL
            AND base_at_ms<=valid_from_ms AND valid_from_ms=assessed_at_ms AND valid_from_ms<valid_until_ms
            AND valid_until_ms<=binding_end_at_assessment_ms AND uncertainty_ms BETWEEN 1 AND 9007199254740991
            AND valid_from_ms-base_at_ms<=uncertainty_ms AND received_mono_ms BETWEEN 0 AND 9007199254740991 AND max_drift_ppm>=0 AND max_drift_ppm<1000000)
        OR (outcome<>'recorded' AND clock_sync_id IS NULL AND base_at_ms IS NULL AND uncertainty_ms IS NULL
            AND valid_from_ms IS NULL AND valid_until_ms IS NULL AND received_mono_ms IS NULL AND max_drift_ppm IS NULL)),
    INDEX ix_clock_profile_interval (capture_stream_id,valid_from_ms,valid_until_ms),
    INDEX ix_clock_receipt_payload_request (payload_account_id,payload_request_id),
    INDEX ix_clock_receipt_payload_challenge (payload_challenge_id),
    INDEX ix_clock_receipt_payload_sync (payload_clock_sync_id)
);
