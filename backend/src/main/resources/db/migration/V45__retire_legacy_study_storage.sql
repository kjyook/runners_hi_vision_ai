-- Refuse the cutover before modifying permanent storage unless legacy data has already been drained.
CREATE TEMPORARY TABLE rhv_v45_retirement_preflight (
    raw_drained BOOLEAN NOT NULL,
    photo_transfer_drained BOOLEAN NOT NULL,
    report_jobs_closed BOOLEAN NOT NULL,
    session_metadata_valid BOOLEAN NOT NULL,
    CONSTRAINT v45_legacy_observation_records_must_be_drained CHECK (raw_drained=TRUE),
    CONSTRAINT v45_legacy_photo_records_must_be_drained CHECK (photo_transfer_drained=TRUE),
    CONSTRAINT v45_report_publication_jobs_must_be_closed CHECK (report_jobs_closed=TRUE),
    CONSTRAINT v45_legacy_session_metadata_must_match_study_events CHECK (session_metadata_valid=TRUE)
);

INSERT INTO rhv_v45_retirement_preflight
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
    NOT EXISTS(SELECT 1 FROM rhv_report_publication_job WHERE status IN ('snapshotting','running','finishing')),
    NOT EXISTS(SELECT 1 FROM rhv_intake_event_commit m
        JOIN rhv_study_event e USING (event_id,event_revision)
        JOIN rhv_device_registration d ON d.device_id=e.device_id
        WHERE e.provenance<>'observation_intake' OR m.session_id<>e.session_id OR m.account_id<>d.account_id
            OR e.facility_id<>d.facility_id OR e.student_id<>d.student_id);

DROP TEMPORARY TABLE rhv_v45_retirement_preflight;

ALTER TABLE rhv_study_event
    ADD COLUMN legacy_intake_commit_revision BIGINT NULL,
    ADD COLUMN legacy_intake_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT chk_study_event_intake_source CHECK (
        (legacy_intake_commit_revision IS NULL AND legacy_intake_account_id IS NULL)
        OR (provenance='observation_intake' AND legacy_intake_commit_revision IS NOT NULL AND legacy_intake_account_id IS NOT NULL)),
    ADD CONSTRAINT fk_study_event_legacy_intake_account FOREIGN KEY (legacy_intake_account_id) REFERENCES rhv_account(account_id);

UPDATE rhv_study_event e
JOIN rhv_intake_event_commit m USING (event_id,event_revision)
SET e.legacy_intake_commit_revision=m.commit_revision, e.legacy_intake_account_id=m.account_id;

DROP TABLE rhv_report_evidence_intent, rhv_report_evidence_selection;
DROP TABLE rhv_interval_evidence_selection, rhv_interval_evidence_day;
DROP TABLE rhv_evidence_request, rhv_evidence_asset, rhv_evidence_local, rhv_evidence_mutex;
DROP TABLE rhv_observation_assessment_audit, rhv_capture_assessment_audit;
DROP TABLE rhv_observation_alias, rhv_observation_state, rhv_observation, rhv_observation_key, rhv_capture;
DROP TABLE rhv_assessment_legacy_boundary, rhv_intake_event_commit, rhv_intake_revision, rhv_study_input_mode;
