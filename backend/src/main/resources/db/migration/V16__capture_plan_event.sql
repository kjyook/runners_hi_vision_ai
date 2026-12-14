-- Independent of policy issuance (V14) and teacher confirmation (V15).
-- One immutable event per plan/kind, including independently received STOP.
CREATE TABLE rhv_capture_plan_event (
    plan_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    received_at_ms BIGINT NOT NULL,
    occurred_at_ms BIGINT NULL,
    submission_json JSON NOT NULL,
    receipt_json JSON NOT NULL,
    PRIMARY KEY (plan_id, event_kind),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    FOREIGN KEY (capture_stream_id) REFERENCES rhv_capture_stream_binding(capture_stream_id),
    CONSTRAINT chk_capture_plan_event_kind CHECK (event_kind IN ('start', 'stop')),
    CONSTRAINT chk_capture_plan_event_time CHECK (occurred_at_ms IS NULL OR occurred_at_ms <= received_at_ms),
    INDEX ix_capture_plan_event_scope_cutoff (facility_id, student_id, received_at_ms, session_id)
);
