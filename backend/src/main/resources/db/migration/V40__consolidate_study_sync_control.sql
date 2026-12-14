-- A facility gate and student/day quotas have distinct keys in the same control table.
RENAME TABLE rhv_study_interval_student_day TO rhv_study_sync_control;
ALTER TABLE rhv_study_sync_control
    ADD CONSTRAINT chk_study_sync_scope CHECK (
        (student_id <> '' AND service_date <> '') OR
        (student_id = '' AND service_date = '' AND interval_count = 0 AND revision_count = 0
            AND stored_bytes = 0 AND recent_receipt_count = 0)
    );
INSERT INTO rhv_study_sync_control (facility_id, student_id, service_date)
SELECT facility_id, '', '' FROM rhv_study_interval_facility_gate;
-- The empty facility is reserved for the cross-facility intake/cleanup lock.
INSERT INTO rhv_study_sync_control (facility_id, student_id, service_date) VALUES ('', '', '');
DROP TABLE rhv_study_interval_facility_gate;
