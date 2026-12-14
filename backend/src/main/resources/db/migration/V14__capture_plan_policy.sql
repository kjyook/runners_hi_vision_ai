-- Server-owned capture-policy companions. No historical policy backfill, image bytes or metadata TTL.
CREATE TABLE rhv_capture_plan_policy_mutex (
    singleton TINYINT PRIMARY KEY,
    CONSTRAINT chk_capture_plan_policy_mutex CHECK (singleton = 1)
);
INSERT INTO rhv_capture_plan_policy_mutex VALUES (1);

CREATE TABLE rhv_capture_plan_policy (
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    policy_receipt_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    binding_revision VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_session_key_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    stream_record_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    settings_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    policy_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    issued_at_ms BIGINT NOT NULL,
    valid_until_ms BIGINT NOT NULL,
    record_json JSON NOT NULL,
    payload_capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.policy.captureStreamId'))) STORED,
    payload_policy_receipt_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.policy.policyReceiptId'))) STORED,
    payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.accountId'))) STORED,
    FOREIGN KEY (capture_stream_id) REFERENCES rhv_capture_stream_binding(capture_stream_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    CONSTRAINT chk_capture_plan_policy_interval CHECK (issued_at_ms < valid_until_ms),
    INDEX ix_capture_plan_policy_payload_stream (payload_capture_stream_id),
    INDEX ix_capture_plan_policy_payload_receipt (payload_policy_receipt_id),
    INDEX ix_capture_plan_policy_scope (facility_id, student_id, device_id)
);

CREATE TABLE rhv_capture_plan_policy_request (
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    policy_receipt_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_session_key_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    received_at_ms BIGINT NOT NULL,
    record_json JSON NOT NULL,
    payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.accountId'))) STORED,
    payload_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.request.requestId'))) STORED,
    payload_capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.request.captureStreamId'))) STORED,
    payload_policy_receipt_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.policyReceiptId'))) STORED,
    PRIMARY KEY (account_id, request_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (policy_receipt_id) REFERENCES rhv_capture_plan_policy(policy_receipt_id),
    FOREIGN KEY (capture_stream_id) REFERENCES rhv_capture_stream_binding(capture_stream_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    INDEX ix_capture_plan_policy_request_payload (payload_account_id, payload_request_id),
    INDEX ix_capture_plan_policy_request_scope (facility_id, student_id, capture_stream_id)
);
