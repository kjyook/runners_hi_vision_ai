-- Revision zero carries interval identity; positive revisions carry immutable received payloads.
CREATE TABLE rhv_study_interval (
    row_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    interval_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    interval_revision BIGINT NOT NULL DEFAULT 0,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    window_start_ms BIGINT NOT NULL,
    window_end_ms BIGINT NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    plan_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_min_ordinal BIGINT NULL,
    source_max_ordinal BIGINT NULL,
    source_has_ordinals TINYINT GENERATED ALWAYS AS (source_min_ordinal IS NOT NULL) STORED,
    identity_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    latest_revision BIGINT NULL,
    latest_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    batch_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    received_at_ms BIGINT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    server_policy_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    model_registry_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    canonical_bytes INT NULL,
    packed_payload MEDIUMBLOB NULL,
    UNIQUE KEY uq_study_interval_revision (interval_id,interval_revision),
    UNIQUE KEY uq_study_interval_batch (batch_id),
    CONSTRAINT chk_study_interval_window CHECK (
        window_start_ms < window_end_ms AND interval_revision BETWEEN 0 AND 9007199254740991
    ),
    CONSTRAINT chk_study_interval_scope CHECK (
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
    INDEX ix_study_interval_source_order(facility_id,student_id,device_id,session_id,capture_stream_id,plan_id,source_has_ordinals,window_start_ms,source_min_ordinal,source_max_ordinal),
    INDEX ix_study_interval_overlap(facility_id,student_id,service_date,interval_revision,window_start_ms,window_end_ms),
    INDEX ix_study_interval_latest_end(facility_id,student_id,service_date,interval_revision,window_end_ms),
    INDEX ix_study_interval_stream(capture_stream_id,plan_id,interval_id),
    INDEX ix_study_interval_asof(facility_id,student_id,service_date,received_at_ms,row_id),
    INDEX ix_study_interval_watermark(facility_id,service_date,row_id),
    INDEX ix_study_interval_latest(facility_id,student_id,service_date,interval_id,interval_revision),
    INDEX ix_study_interval_revision_stream(capture_stream_id,row_id),
    INDEX ix_study_interval_retention_scope(facility_id,service_date)
);

-- Preserve the original receipt row IDs used by report watermarks.
INSERT INTO rhv_study_interval
    (row_id, interval_id, interval_revision, batch_id, account_id, facility_id, student_id, device_id,
     capture_stream_id, service_date, window_start_ms, window_end_ms, received_at_ms, content_hash,
     server_policy_hash, model_registry_version, canonical_bytes, packed_payload)
SELECT row_id, interval_id, interval_revision, batch_id, account_id, facility_id, student_id, device_id,
       capture_stream_id, service_date, window_start_ms, window_end_ms, received_at_ms, content_hash,
       server_policy_hash, model_registry_version, canonical_bytes, packed_payload
FROM rhv_study_interval_revision;

INSERT INTO rhv_study_interval
    (interval_id, account_id, facility_id, student_id, device_id, session_id, capture_stream_id, plan_id,
     service_date, window_start_ms, window_end_ms, source_min_ordinal, source_max_ordinal,
     identity_hash, latest_revision, latest_hash)
SELECT interval_id, account_id, facility_id, student_id, device_id, session_id, capture_stream_id, plan_id,
       service_date, window_start_ms, window_end_ms, source_min_ordinal, source_max_ordinal,
       identity_hash, latest_revision, latest_hash
FROM rhv_study_interval_root;

DROP TABLE rhv_study_interval_revision, rhv_study_interval_root;

-- These projections retain the existing hot-path SQL and constrain writes to the correct row kind.
CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_study_interval_root AS
SELECT interval_id, account_id, facility_id, student_id, device_id, session_id, capture_stream_id, plan_id,
       service_date, window_start_ms, window_end_ms, source_min_ordinal, source_max_ordinal, source_has_ordinals,
       identity_hash, latest_revision, latest_hash
FROM rhv_study_interval
WHERE interval_revision=0
WITH CHECK OPTION;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_study_interval_revision AS
SELECT row_id, interval_id, interval_revision, batch_id, account_id, facility_id, student_id, device_id,
       capture_stream_id, service_date, window_start_ms, window_end_ms, received_at_ms, content_hash,
       server_policy_hash, model_registry_version, canonical_bytes, packed_payload
FROM rhv_study_interval
WHERE interval_revision>0
WITH CHECK OPTION;
