-- Installs the split storage without rewriting or deleting historical reports on deployment.
ALTER TABLE rhv_report_student
    ADD COLUMN summary_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN detail_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD INDEX ix_report_student_retention_date(service_date, facility_id, report_id, revision),
    ADD INDEX ix_report_student_split(payload_schema, summary_hash, report_id, revision);
ALTER TABLE rhv_report_bundle
    ADD COLUMN summary_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD INDEX ix_report_bundle_split(storage_kind, publication_state, summary_hash, service_date, facility_id, revision);
ALTER TABLE rhv_report_day ADD INDEX ix_report_day_retention_date(service_date, facility_id);
ALTER TABLE rhv_study_interval_student_day
    ADD INDEX ix_study_interval_day_retention_date(service_date, facility_id, student_id);

CREATE TABLE rhv_report_student_detail (
    report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    detail_json LONGTEXT NOT NULL,
    PRIMARY KEY(report_id, revision),
    CONSTRAINT fk_report_student_detail_revision
        FOREIGN KEY(report_id, revision) REFERENCES rhv_report_student(report_id, revision) ON DELETE CASCADE,
    CONSTRAINT chk_report_student_detail_json CHECK(JSON_VALID(detail_json))
);

-- Canonical wire timestamps are UTC with millisecond precision. Receipt indexes cover undated rows.
ALTER TABLE rhv_capture
    ADD COLUMN retention_event_at VARCHAR(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin
        GENERATED ALWAYS AS (LEFT(JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.submission.capturedAt')),40)) VIRTUAL,
    ADD INDEX ix_capture_retention_event(retention_event_at, capture_id);
ALTER TABLE rhv_observation
    ADD COLUMN retention_event_at VARCHAR(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin
        GENERATED ALWAYS AS (LEFT(JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.revision.submission.analyzedAt')),40)) VIRTUAL,
    ADD INDEX ix_observation_retention_event(retention_event_at, observation_id);

-- Maintenance claims a facility/day before deleting bounded chunks of the expired data.
ALTER TABLE rhv_study_interval_root
    ADD INDEX ix_interval_root_retention_scope(facility_id, service_date);
ALTER TABLE rhv_study_interval_revision
    ADD INDEX ix_interval_revision_retention_scope(facility_id, service_date);
ALTER TABLE rhv_study_recent_receipt
    ADD INDEX ix_study_receipt_retention_scope(facility_id, service_date);
ALTER TABLE rhv_study_recent_projection
    ADD INDEX ix_study_projection_retention_scope(facility_id, service_date);
