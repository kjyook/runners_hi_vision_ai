-- Independent compact intake gate. Shared admission precedes allocating a revision row ID.
CREATE TABLE rhv_study_interval_facility_gate (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY
);
INSERT INTO rhv_study_interval_facility_gate(facility_id) SELECT facility_id FROM rhv_facility;

CREATE TABLE rhv_study_interval_student_day (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    interval_count BIGINT NOT NULL DEFAULT 0,
    revision_count BIGINT NOT NULL DEFAULT 0,
    stored_bytes BIGINT NOT NULL DEFAULT 0,
    recent_receipt_count BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY(facility_id,student_id,service_date),
    CHECK (interval_count >= 0 AND revision_count >= interval_count AND stored_bytes >= 0 AND recent_receipt_count >= 0)
);

-- No cascade to historical statistics when mutable accounts, devices or memberships change.
CREATE TABLE rhv_study_input_mode (
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_mode VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    claimed_at_ms BIGINT NOT NULL,
    CHECK (input_mode IN ('raw-observations-v1','interval-v1')),
    INDEX ix_study_input_mode_scope(facility_id,student_id,capture_stream_id)
);
-- Existing canonical raw streams retain their mode; no raw payload is rewritten.
INSERT INTO rhv_study_input_mode(capture_stream_id,account_id,facility_id,student_id,device_id,session_id,input_mode,claimed_at_ms)
SELECT b.capture_stream_id,b.account_id,b.facility_id,b.student_id,b.device_id,b.session_id,'raw-observations-v1',MIN(c.received_at_ms)
FROM rhv_capture_stream_binding b JOIN rhv_capture c
  ON c.facility_id=b.facility_id AND c.student_id=b.student_id AND c.device_id=b.device_id AND c.account_id=b.account_id
  AND JSON_UNQUOTE(JSON_EXTRACT(c.record_json,'$.submission.captureStreamId'))=b.capture_stream_id
GROUP BY b.capture_stream_id,b.account_id,b.facility_id,b.student_id,b.device_id,b.session_id;

CREATE TABLE rhv_study_interval_root (
    interval_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    window_start_ms BIGINT NOT NULL,
    window_end_ms BIGINT NOT NULL,
    source_min_ordinal BIGINT NULL,
    source_max_ordinal BIGINT NULL,
    source_has_ordinals TINYINT GENERATED ALWAYS AS (source_min_ordinal IS NOT NULL) STORED,
    identity_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    latest_revision BIGINT NOT NULL,
    latest_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    CHECK (window_start_ms<window_end_ms AND latest_revision BETWEEN 0 AND 9007199254740991),
    CHECK ((source_min_ordinal IS NULL AND source_max_ordinal IS NULL) OR
           (source_min_ordinal IS NOT NULL AND source_max_ordinal IS NOT NULL AND
            source_min_ordinal>=0 AND source_min_ordinal<=source_max_ordinal AND source_max_ordinal<=9007199254740991)),
    INDEX ix_study_interval_source_order(facility_id,student_id,device_id,session_id,capture_stream_id,plan_id,source_has_ordinals,window_start_ms,source_min_ordinal,source_max_ordinal),
    INDEX ix_study_interval_latest_end(facility_id,student_id,service_date,window_end_ms),
    INDEX ix_study_interval_overlap(facility_id,student_id,service_date,window_start_ms,window_end_ms),
    INDEX ix_study_interval_stream(capture_stream_id,plan_id,interval_id)
);

CREATE TABLE rhv_study_interval_revision (
    row_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    interval_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    interval_revision BIGINT NOT NULL,
    batch_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    window_start_ms BIGINT NOT NULL,
    window_end_ms BIGINT NOT NULL,
    received_at_ms BIGINT NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    server_policy_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    model_registry_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    canonical_bytes INT NOT NULL,
    packed_payload MEDIUMBLOB NOT NULL,
    UNIQUE KEY uq_study_interval_revision(interval_id,interval_revision),
    CHECK (interval_revision BETWEEN 1 AND 9007199254740991),
    CHECK (window_start_ms<window_end_ms AND canonical_bytes BETWEEN 1 AND 524288 AND OCTET_LENGTH(packed_payload) BETWEEN 1 AND 525312),
    INDEX ix_study_interval_asof(facility_id,student_id,service_date,received_at_ms,row_id),
    INDEX ix_study_interval_watermark(facility_id,service_date,row_id),
    INDEX ix_study_interval_latest(facility_id,student_id,service_date,interval_id,interval_revision),
    INDEX ix_study_interval_revision_stream(capture_stream_id,row_id)
);

-- Only immutable receipt identity is appended; historical recent-state payloads are not copied.
CREATE TABLE rhv_study_recent_receipt (
    snapshot_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    received_at_ms BIGINT NOT NULL,
    INDEX ix_study_recent_receipt_scope(facility_id,student_id,service_date,snapshot_id)
);
CREATE TABLE rhv_study_recent_projection (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    snapshot_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    as_of_ms BIGINT NOT NULL,
    window_start_ms BIGINT NOT NULL,
    window_end_ms BIGINT NOT NULL,
    canonical_bytes INT NOT NULL,
    packed_payload MEDIUMBLOB NOT NULL,
    stale BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY(facility_id,student_id,service_date),
    CHECK (window_start_ms<window_end_ms AND as_of_ms=window_end_ms),
    CHECK (canonical_bytes BETWEEN 1 AND 1048576 AND OCTET_LENGTH(packed_payload) BETWEEN 1 AND 1049600)
);
