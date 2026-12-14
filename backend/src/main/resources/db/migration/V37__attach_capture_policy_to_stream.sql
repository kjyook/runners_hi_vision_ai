CREATE TEMPORARY TABLE capture_policy_merge_preflight (valid BOOLEAN NOT NULL CHECK (valid=TRUE));
INSERT INTO capture_policy_merge_preflight
SELECT NOT EXISTS (
    SELECT 1 FROM rhv_capture_plan_policy p JOIN rhv_capture_stream_binding s USING (capture_stream_id)
    WHERE NOT (p.account_id=s.account_id AND p.facility_id=s.facility_id AND p.student_id=s.student_id
        AND p.device_id=s.device_id AND p.binding_revision=s.binding_revision)
);
DROP TEMPORARY TABLE capture_policy_merge_preflight;

ALTER TABLE rhv_capture_stream_binding
    ADD COLUMN policy_receipt_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN policy_auth_session_key_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN policy_stream_record_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN policy_settings_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN policy_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN policy_issued_at_ms BIGINT NULL,
    ADD COLUMN policy_valid_until_ms BIGINT NULL,
    ADD COLUMN policy_record_json JSON NULL,
    ADD COLUMN policy_payload_capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(policy_record_json,'$.policy.captureStreamId'))) STORED,
    ADD COLUMN policy_payload_receipt_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(policy_record_json,'$.policy.policyReceiptId'))) STORED,
    ADD COLUMN policy_payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(policy_record_json,'$.accountId'))) STORED,
    ADD UNIQUE KEY uq_stream_policy_receipt (policy_receipt_id),
    ADD KEY ix_stream_policy_payload_stream (policy_payload_capture_stream_id),
    ADD KEY ix_stream_policy_payload_receipt (policy_payload_receipt_id),
    ADD CONSTRAINT chk_stream_policy_fields CHECK (
        (policy_receipt_id IS NULL AND policy_record_json IS NULL AND policy_auth_session_key_hash IS NULL
            AND policy_stream_record_hash IS NULL AND policy_settings_version IS NULL AND policy_hash IS NULL
            AND policy_issued_at_ms IS NULL AND policy_valid_until_ms IS NULL)
        OR (policy_receipt_id IS NOT NULL AND policy_record_json IS NOT NULL AND policy_auth_session_key_hash IS NOT NULL
            AND policy_stream_record_hash IS NOT NULL AND policy_settings_version IS NOT NULL AND policy_hash IS NOT NULL
            AND policy_issued_at_ms IS NOT NULL AND policy_valid_until_ms IS NOT NULL AND policy_issued_at_ms<policy_valid_until_ms)
    );

UPDATE rhv_capture_stream_binding s JOIN rhv_capture_plan_policy p USING (capture_stream_id)
SET s.policy_receipt_id=p.policy_receipt_id,s.policy_auth_session_key_hash=p.auth_session_key_hash,
    s.policy_stream_record_hash=p.stream_record_hash,s.policy_settings_version=p.settings_version,s.policy_hash=p.policy_hash,
    s.policy_issued_at_ms=p.issued_at_ms,s.policy_valid_until_ms=p.valid_until_ms,s.policy_record_json=p.record_json;

ALTER TABLE rhv_capture_plan_policy_request
    DROP FOREIGN KEY rhv_capture_plan_policy_request_ibfk_2,
    ADD CONSTRAINT fk_capture_policy_request_stream_receipt FOREIGN KEY (policy_receipt_id)
        REFERENCES rhv_capture_stream_binding(policy_receipt_id);
DROP TABLE rhv_capture_plan_policy;
DROP TABLE rhv_capture_plan_policy_mutex;
