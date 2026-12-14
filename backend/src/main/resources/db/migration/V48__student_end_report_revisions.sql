-- END events also hold the durable scheduling state. Existing events remain historical.
ALTER TABLE rhv_study_event
    ADD COLUMN end_report_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN end_report_due_ms BIGINT NULL,
    ADD INDEX ix_study_end_report_due (end_report_due_ms, report_source_seq),
    ADD INDEX ix_study_end_report_scope (facility_id, end_report_date, student_id, report_source_seq),
    ADD CONSTRAINT chk_study_end_report_event CHECK (
        end_report_date IS NULL AND end_report_due_ms IS NULL OR
        end_report_date IS NOT NULL AND provenance='study_command' AND event_revision=1
            AND JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.kind'))='end'
    );

-- Student-only revisions have no facility bundle. They still use the existing
-- detail lifecycle and the same report/revision key for teacher confirmations.
ALTER TABLE rhv_report_student_data
    DROP CHECK rhv_report_student_data_chk_2,
    ADD COLUMN end_event_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN end_input_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN end_published_at_ms BIGINT NULL,
    ADD INDEX ix_student_end_report_revisions (facility_id, service_date, student_id, end_event_id, revision),
    ADD INDEX ix_student_end_report_expiry (facility_revision, service_date, facility_id),
    ADD CONSTRAINT chk_student_report_public_record CHECK (record_kind<>'student' OR (
        facility_id IS NOT NULL AND service_date IS NOT NULL AND student_id IS NOT NULL
        AND record_json IS NOT NULL AND JSON_VALID(record_json)
        AND ((facility_revision IS NOT NULL AND end_event_id IS NULL AND end_input_hash IS NULL
                  AND end_published_at_ms IS NULL)
             OR (facility_revision IS NULL AND end_event_id IS NOT NULL AND end_input_hash IS NOT NULL
                  AND end_published_at_ms IS NOT NULL AND summary_hash IS NOT NULL AND detail_hash IS NOT NULL
                  AND semantic_hash IS NOT NULL AND payload_schema='bounded-student-payload-v1'))
        AND ((payload_schema='legacy-report-v1' AND source_kind='raw-observations-v1') OR
             (payload_schema='bounded-student-payload-v1' AND payload_hash IS NOT NULL
                AND source_kind IN ('raw-observations-v1','interval-v1','no-data-v1','mixed-unsupported-v1')))
    ));
