ALTER TABLE rhv_study_interval
    ADD COLUMN delivery_recovery_payload MEDIUMBLOB NULL,
    ADD COLUMN delivery_recovery_due_ms BIGINT NULL,
    ADD COLUMN delivery_recovery_expires_ms BIGINT NULL,
    ADD COLUMN delivery_recovery_requires_grant BOOLEAN NOT NULL DEFAULT FALSE,
    ADD INDEX ix_study_interval_delivery_due(interval_revision,delivery_recovery_due_ms,row_id),
    ADD INDEX ix_study_interval_recovery_expiry(interval_revision,delivery_recovery_expires_ms,row_id),
    ADD CONSTRAINT chk_study_interval_recovery CHECK (
        (delivery_recovery_payload IS NULL AND delivery_recovery_due_ms IS NULL AND delivery_recovery_expires_ms IS NULL AND NOT delivery_recovery_requires_grant)
        OR (interval_revision=-1 AND delivery_recovery_payload IS NOT NULL AND delivery_recovery_due_ms IS NOT NULL
            AND delivery_recovery_expires_ms IS NOT NULL AND OCTET_LENGTH(delivery_recovery_payload) BETWEEN 1 AND 1048576)
    );

CREATE OR REPLACE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_study_interval_delivery AS
SELECT row_id, interval_id AS delivery_id, interval_revision, account_id, facility_id, student_id, device_id,
       capture_stream_id, session_id, service_date, window_start_ms, window_end_ms, received_at_ms,
       content_hash AS submission_hash, delivery_login_id, delivery_auth_version, delivery_issued_at_ms,
       delivery_session_hash, delivery_published_at_ms, delivery_result_json, delivery_retryable, delivery_generation,
       delivery_recovery_payload, delivery_recovery_due_ms, delivery_recovery_expires_ms, delivery_recovery_requires_grant
FROM rhv_study_interval
WHERE interval_revision=-1
WITH CHECK OPTION;

CREATE INDEX ix_supervision_sample_outcome_received ON rhv_supervision_status_sample (outcome, received_at);
