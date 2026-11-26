CREATE TEMPORARY TABLE capture_clock_exchange_preflight (valid BOOLEAN NOT NULL CHECK (valid=TRUE));
INSERT INTO capture_clock_exchange_preflight
SELECT NOT EXISTS (
    SELECT 1 FROM rhv_capture_clock_receipt r JOIN rhv_capture_clock_challenge c USING (challenge_id)
    WHERE NOT (c.account_id=r.account_id AND c.capture_stream_id=r.capture_stream_id AND c.facility_id=r.facility_id
        AND c.student_id=r.student_id AND c.device_id=r.device_id AND c.binding_revision=r.binding_revision
        AND c.policy_version=r.policy_version AND c.consumed_request_id<=>r.request_id AND c.consumed_at_ms<=>r.assessed_at_ms)
) AND NOT EXISTS (
    SELECT 1 FROM rhv_capture_clock_challenge c LEFT JOIN rhv_capture_clock_receipt r USING (challenge_id)
    WHERE c.consumed_request_id IS NOT NULL AND r.challenge_id IS NULL
);
DROP TEMPORARY TABLE capture_clock_exchange_preflight;

RENAME TABLE rhv_capture_clock_challenge TO rhv_capture_clock_exchange;

ALTER TABLE rhv_capture_clock_exchange
    ADD COLUMN receipt_auth_session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN outcome VARCHAR(32) NULL,
    ADD COLUMN binding_end_at_assessment_ms BIGINT NULL,
    ADD COLUMN clock_sync_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN base_at_ms BIGINT NULL,
    ADD COLUMN uncertainty_ms BIGINT NULL,
    ADD COLUMN valid_from_ms BIGINT NULL,
    ADD COLUMN valid_until_ms BIGINT NULL,
    ADD COLUMN received_mono_ms DOUBLE NULL,
    ADD COLUMN max_drift_ppm DOUBLE NULL,
    ADD COLUMN receipt_record_json JSON NULL,
    ADD COLUMN receipt_payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(receipt_record_json,'$.accountId'))) STORED,
    ADD COLUMN receipt_payload_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(receipt_record_json,'$.request.requestId'))) STORED,
    ADD COLUMN receipt_payload_challenge_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(receipt_record_json,'$.request.challengeId'))) STORED,
    ADD COLUMN receipt_payload_clock_sync_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(receipt_record_json,'$.measurement.clockSyncId'))) STORED,
    ADD UNIQUE KEY uq_clock_exchange_commit (account_id,consumed_request_id),
    ADD UNIQUE KEY uq_clock_exchange_sync (clock_sync_id),
    ADD INDEX ix_clock_exchange_profile (capture_stream_id,valid_from_ms,valid_until_ms),
    ADD INDEX ix_clock_exchange_payload_receipt (receipt_payload_account_id,receipt_payload_request_id),
    ADD INDEX ix_clock_exchange_payload_challenge (receipt_payload_challenge_id),
    ADD INDEX ix_clock_exchange_payload_sync (receipt_payload_clock_sync_id);

-- Consumed marker and terminal response must agree before any source is removed.
UPDATE rhv_capture_clock_exchange c JOIN rhv_capture_clock_receipt r USING (challenge_id)
SET c.receipt_record_json=r.record_json,c.receipt_auth_session_key=r.auth_session_key,c.outcome=r.outcome,
    c.binding_end_at_assessment_ms=r.binding_end_at_assessment_ms,c.clock_sync_id=r.clock_sync_id,
    c.base_at_ms=r.base_at_ms,c.uncertainty_ms=r.uncertainty_ms,c.valid_from_ms=r.valid_from_ms,c.valid_until_ms=r.valid_until_ms,
    c.received_mono_ms=r.received_mono_ms,c.max_drift_ppm=r.max_drift_ppm;

ALTER TABLE rhv_capture_clock_exchange
    ADD CONSTRAINT chk_clock_exchange_receipt CHECK (
        (consumed_request_id IS NULL AND receipt_record_json IS NULL AND receipt_auth_session_key IS NULL
            AND outcome IS NULL AND binding_end_at_assessment_ms IS NULL
            AND clock_sync_id IS NULL AND base_at_ms IS NULL AND uncertainty_ms IS NULL AND valid_from_ms IS NULL
            AND valid_until_ms IS NULL AND received_mono_ms IS NULL AND max_drift_ppm IS NULL)
        OR (consumed_request_id IS NOT NULL AND receipt_record_json IS NOT NULL AND receipt_auth_session_key IS NOT NULL
            AND outcome IS NOT NULL AND binding_end_at_assessment_ms IS NOT NULL
            AND ((outcome='recorded' AND clock_sync_id IS NOT NULL AND base_at_ms IS NOT NULL AND uncertainty_ms IS NOT NULL
                    AND valid_from_ms IS NOT NULL AND valid_until_ms IS NOT NULL AND received_mono_ms IS NOT NULL AND max_drift_ppm IS NOT NULL
                    AND base_at_ms<=valid_from_ms AND valid_from_ms=consumed_at_ms AND valid_from_ms<valid_until_ms
                    AND valid_until_ms<=binding_end_at_assessment_ms AND uncertainty_ms BETWEEN 1 AND 9007199254740991
                    AND valid_from_ms-base_at_ms<=uncertainty_ms AND received_mono_ms BETWEEN 0 AND 9007199254740991 AND max_drift_ppm>=0 AND max_drift_ppm<1000000)
                OR (outcome IN ('invalid_measurement','stream_inactive') AND clock_sync_id IS NULL AND base_at_ms IS NULL AND uncertainty_ms IS NULL
                    AND valid_from_ms IS NULL AND valid_until_ms IS NULL AND received_mono_ms IS NULL AND max_drift_ppm IS NULL)))
    );

ALTER TABLE rhv_capture_assessment_audit
    DROP FOREIGN KEY rhv_capture_assessment_audit_ibfk_6,
    ADD CONSTRAINT fk_capture_audit_clock_exchange FOREIGN KEY (known_clock_sync_id)
        REFERENCES rhv_capture_clock_exchange(clock_sync_id);
DROP TABLE rhv_capture_clock_receipt;
