-- Fail before the first schema change of the V29 cutover if V45 cannot retire legacy storage.
-- Run the upgrade with legacy writers stopped and a verified database backup.
CREATE TEMPORARY TABLE rhv_v30_retirement_preflight (
    raw_drained BOOLEAN NOT NULL,
    photo_transfer_drained BOOLEAN NOT NULL,
    report_jobs_closed BOOLEAN NOT NULL,
    CONSTRAINT v30_legacy_observation_records_must_be_drained CHECK (raw_drained=TRUE),
    CONSTRAINT v30_legacy_photo_records_must_be_drained CHECK (photo_transfer_drained=TRUE),
    CONSTRAINT v30_report_publication_jobs_must_be_closed CHECK (report_jobs_closed=TRUE)
);

INSERT INTO rhv_v30_retirement_preflight
SELECT
    NOT (EXISTS(SELECT 1 FROM rhv_capture)
        OR EXISTS(SELECT 1 FROM rhv_observation)
        OR EXISTS(SELECT 1 FROM rhv_observation_key)
        OR EXISTS(SELECT 1 FROM rhv_observation_alias)
        OR EXISTS(SELECT 1 FROM rhv_observation_state)
        OR EXISTS(SELECT 1 FROM rhv_capture_assessment_audit)
        OR EXISTS(SELECT 1 FROM rhv_observation_assessment_audit)
        OR EXISTS(SELECT 1 FROM rhv_study_input_mode m
            JOIN rhv_capture_stream_binding b USING (capture_stream_id)
            WHERE m.input_mode='raw-observations-v1' AND b.valid_until_ms>CAST(UNIX_TIMESTAMP()*1000 AS UNSIGNED))),
    NOT (EXISTS(SELECT 1 FROM rhv_evidence_local)
        OR EXISTS(SELECT 1 FROM rhv_evidence_request)
        OR EXISTS(SELECT 1 FROM rhv_evidence_asset)
        OR EXISTS(SELECT 1 FROM rhv_report_evidence_selection)
        OR EXISTS(SELECT 1 FROM rhv_report_evidence_intent)
        OR EXISTS(SELECT 1 FROM rhv_interval_evidence_selection)),
    NOT EXISTS(SELECT 1 FROM rhv_report_publication_job WHERE status IN ('snapshotting','running','finishing'));

DROP TEMPORARY TABLE rhv_v30_retirement_preflight;

-- A student and calendar date own both the reflection and the current routine.
CREATE TABLE rhv_nav_day_plan (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    study_date DATE NOT NULL,
    satisfaction INT NULL,
    memo VARCHAR(1000) NULL,
    reflection_updated_at TIMESTAMP(3) NULL,
    routine_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    routine_generated_by VARCHAR(16) NULL,
    routine_algorithm_version VARCHAR(32) NULL,
    routine_created_at TIMESTAMP(3) NULL,
    routine_updated_at TIMESTAMP(3) NULL,
    routine_blocks JSON NULL,
    PRIMARY KEY (facility_id, student_id, study_date),
    UNIQUE KEY uq_nav_day_routine (routine_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_day_satisfaction CHECK (satisfaction IS NULL OR satisfaction BETWEEN 1 AND 5),
    CONSTRAINT chk_nav_day_generation CHECK (routine_generated_by IS NULL OR routine_generated_by IN ('RULE','EDITED')),
    CONSTRAINT chk_nav_day_blocks CHECK (routine_blocks IS NULL OR JSON_TYPE(routine_blocks)='ARRAY')
);

INSERT INTO rhv_nav_day_plan (facility_id, student_id, study_date, satisfaction, memo, reflection_updated_at)
SELECT facility_id, student_id, study_date, satisfaction, memo, updated_at FROM rhv_nav_daily_reflection;

INSERT INTO rhv_nav_day_plan (facility_id, student_id, study_date, routine_id, routine_generated_by,
    routine_algorithm_version, routine_created_at, routine_updated_at, routine_blocks)
SELECT r.facility_id, r.student_id, r.routine_date, r.routine_id, r.generated_by,
    r.algorithm_version, r.created_at, r.updated_at, COALESCE(b.blocks, JSON_ARRAY())
FROM rhv_nav_routine r
LEFT JOIN (
    SELECT routine_id, JSON_ARRAYAGG(JSON_OBJECT(
        'id', block_id, 'planId', plan_id, 'subjectId', subject_id,
        'startMs', CAST(UNIX_TIMESTAMP(starts_at)*1000 AS SIGNED),
        'endMs', CAST(UNIX_TIMESTAMP(ends_at)*1000 AS SIGNED),
        'type', block_type, 'label', label, 'status', status)) AS blocks
    FROM rhv_nav_routine_block GROUP BY routine_id
) b ON b.routine_id=r.routine_id
ON DUPLICATE KEY UPDATE routine_id=VALUES(routine_id), routine_generated_by=VALUES(routine_generated_by),
    routine_algorithm_version=VALUES(routine_algorithm_version), routine_created_at=VALUES(routine_created_at),
    routine_updated_at=VALUES(routine_updated_at), routine_blocks=VALUES(routine_blocks);

DROP TABLE rhv_nav_routine_block;
DROP TABLE rhv_nav_routine;
DROP TABLE rhv_nav_daily_reflection;
