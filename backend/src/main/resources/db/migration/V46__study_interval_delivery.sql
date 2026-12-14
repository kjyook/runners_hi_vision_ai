-- An admitted packet is a delivery record, separate from accepted interval revisions and report watermarks.
ALTER TABLE rhv_study_interval
    ADD COLUMN delivery_login_id VARCHAR(192) NULL,
    ADD COLUMN delivery_auth_version BIGINT NULL,
    ADD COLUMN delivery_issued_at_ms BIGINT NULL,
    ADD COLUMN delivery_session_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN delivery_published_at_ms BIGINT NULL,
    ADD COLUMN delivery_result_json JSON NULL,
    ADD COLUMN delivery_retryable BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN delivery_generation INT NOT NULL DEFAULT 0,
    DROP CHECK chk_study_interval_window,
    DROP CHECK chk_study_interval_scope,
    ADD CONSTRAINT chk_study_interval_window CHECK (
        window_start_ms < window_end_ms AND interval_revision BETWEEN -1 AND 9007199254740991
    ),
    ADD CONSTRAINT chk_study_interval_scope CHECK (
        (interval_revision=-1 AND session_id IS NOT NULL AND plan_id IS NULL AND identity_hash IS NULL
            AND latest_revision IS NULL AND latest_hash IS NULL AND content_hash IS NOT NULL AND received_at_ms IS NOT NULL
            AND batch_id IS NULL AND server_policy_hash IS NULL AND model_registry_version IS NULL
            AND canonical_bytes IS NULL AND packed_payload IS NULL AND source_min_ordinal IS NULL AND source_max_ordinal IS NULL
            AND delivery_login_id IS NOT NULL AND delivery_auth_version IS NOT NULL AND delivery_issued_at_ms IS NOT NULL
            AND delivery_session_hash IS NOT NULL AND (delivery_result_json IS NOT NULL OR delivery_retryable=FALSE))
        OR
        (interval_revision=0 AND session_id IS NOT NULL AND plan_id IS NOT NULL AND identity_hash IS NOT NULL
            AND latest_revision IS NOT NULL AND latest_revision BETWEEN 0 AND 9007199254740991
            AND batch_id IS NULL AND received_at_ms IS NULL AND content_hash IS NULL AND server_policy_hash IS NULL
            AND model_registry_version IS NULL AND canonical_bytes IS NULL AND packed_payload IS NULL
            AND ((source_min_ordinal IS NULL AND source_max_ordinal IS NULL) OR
                 (source_min_ordinal IS NOT NULL AND source_max_ordinal IS NOT NULL
                    AND source_min_ordinal>=0 AND source_min_ordinal<=source_max_ordinal AND source_max_ordinal<=9007199254740991)))
        OR
        (interval_revision>0 AND batch_id IS NOT NULL AND received_at_ms IS NOT NULL AND content_hash IS NOT NULL
            AND server_policy_hash IS NOT NULL AND model_registry_version IS NOT NULL AND canonical_bytes IS NOT NULL
            AND packed_payload IS NOT NULL AND canonical_bytes BETWEEN 1 AND 524288
            AND OCTET_LENGTH(packed_payload) BETWEEN 1 AND 525312 AND session_id IS NULL AND plan_id IS NULL
            AND identity_hash IS NULL AND latest_revision IS NULL AND latest_hash IS NULL
            AND source_min_ordinal IS NULL AND source_max_ordinal IS NULL)
    ),
    ADD INDEX ix_study_interval_delivery_expiry(interval_revision,service_date,row_id),
    ADD INDEX ix_study_interval_delivery_session(interval_revision,facility_id,student_id,session_id,window_end_ms);

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_study_interval_delivery AS
SELECT row_id, interval_id AS delivery_id, interval_revision, account_id, facility_id, student_id, device_id,
       capture_stream_id, session_id, service_date, window_start_ms, window_end_ms, received_at_ms,
       content_hash AS submission_hash, delivery_login_id, delivery_auth_version, delivery_issued_at_ms,
       delivery_session_hash, delivery_published_at_ms, delivery_result_json, delivery_retryable, delivery_generation
FROM rhv_study_interval
WHERE interval_revision=-1
WITH CHECK OPTION;
