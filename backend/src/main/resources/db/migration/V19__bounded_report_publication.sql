-- Additive storage discriminator. Existing raw JSON, primary keys and confirmation FKs stay intact.
ALTER TABLE rhv_report_day
 ADD COLUMN writer_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'raw-full-v1',
 ADD COLUMN active_job_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
 ADD CONSTRAINT chk_report_day_writer CHECK(writer_kind IN ('raw-full-v1','bounded-v1'));
ALTER TABLE rhv_report_bundle
 ADD COLUMN storage_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'raw-full-v1',
 ADD COLUMN publication_state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'committed',
 ADD COLUMN semantic_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'legacy-raw-v1',
 MODIFY COLUMN published_at_ms BIGINT NULL,
 ADD CONSTRAINT chk_report_storage CHECK(storage_kind IN ('raw-full-v1','bounded-manifest-v1')),
 ADD CONSTRAINT chk_report_visibility CHECK((publication_state='committed' AND published_at_ms IS NOT NULL)
  OR (storage_kind='bounded-manifest-v1' AND publication_state IN ('staging','abandoned') AND published_at_ms IS NULL));
ALTER TABLE rhv_report_student
 ADD COLUMN payload_schema VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'legacy-report-v1',
 ADD COLUMN source_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'raw-observations-v1',
 ADD COLUMN payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 ADD CONSTRAINT chk_report_payload_schema CHECK((payload_schema='legacy-report-v1' AND source_kind='raw-observations-v1')
  OR (payload_schema='bounded-student-payload-v1' AND payload_hash IS NOT NULL AND source_kind IN ('raw-observations-v1','interval-v1','no-data-v1','mixed-unsupported-v1')));

-- Existing command and plan receipt writers hold directory X before insert. Snapshot takes that same
-- barrier before selecting MAX. Sequence alone is not a commit-order guarantee.
ALTER TABLE rhv_session_event_revision ADD COLUMN report_source_seq BIGINT NOT NULL AUTO_INCREMENT,
 ADD UNIQUE KEY uq_session_report_source(report_source_seq);
ALTER TABLE rhv_capture_plan_event ADD COLUMN report_source_seq BIGINT NOT NULL AUTO_INCREMENT,
 ADD UNIQUE KEY uq_plan_report_source(report_source_seq);
CREATE INDEX ix_capture_report_student ON rhv_capture(facility_id,student_id,received_at_ms,commit_revision,capture_id);
CREATE INDEX ix_observation_report_student ON rhv_observation(facility_id,student_id,received_at_ms,commit_revision,capture_id);

CREATE TABLE rhv_report_publication_job (
 job_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 slot VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 candidate_revision BIGINT NOT NULL,
 snapshot_json LONGTEXT NOT NULL,
 status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 owner_token VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
 fence BIGINT NOT NULL DEFAULT 1,
 lease_until_ms BIGINT NULL,
 attempts INT NOT NULL DEFAULT 1,
 roster_cursor VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
 roster_sealed BOOLEAN NOT NULL DEFAULT FALSE,
 member_count INT NOT NULL DEFAULT 0,
 staged_count INT NOT NULL DEFAULT 0,
 failed_count INT NOT NULL DEFAULT 0,
 limited_count INT NOT NULL DEFAULT 0,
 no_data_count INT NOT NULL DEFAULT 0,
 semantic_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 outcome VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
 result_revision BIGINT NULL,
 last_error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 UNIQUE KEY uq_report_job_slot(facility_id,service_date,slot),
 UNIQUE KEY uq_report_job_candidate(facility_id,service_date,candidate_revision),
 INDEX ix_report_job_poll(status,lease_until_ms,job_id),
 FOREIGN KEY(facility_id,service_date) REFERENCES rhv_report_day(facility_id,service_date),
 CONSTRAINT chk_report_job_slot CHECK(slot IN ('first_22','supplement_02')),
 CONSTRAINT chk_report_job_candidate CHECK(candidate_revision BETWEEN 1 AND 9007199254740991),
 CONSTRAINT chk_report_job_state CHECK(status IN ('snapshotting','running','finishing','completed','failed')),
 CONSTRAINT chk_report_job_counts CHECK(member_count>=0 AND staged_count>=0 AND failed_count>=0
  AND staged_count+failed_count<=member_count AND limited_count BETWEEN 0 AND staged_count AND no_data_count BETWEEN 0 AND limited_count),
 CONSTRAINT chk_report_job_lease CHECK(fence>=1 AND attempts>=1 AND ((owner_token IS NULL AND lease_until_ms IS NULL) OR (owner_token IS NOT NULL AND lease_until_ms IS NOT NULL))),
 CONSTRAINT chk_report_job_snapshot CHECK(JSON_VALID(snapshot_json))
);
CREATE TABLE rhv_report_publication_member (
 job_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 roster_json JSON NOT NULL,
 report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 report_revision BIGINT NOT NULL,
 supersedes_json JSON NULL,
 member_state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'pending',
 work_fence BIGINT NULL,
 attempts INT NOT NULL DEFAULT 0,
 stored_report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
 stored_revision BIGINT NULL,
 source_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
 payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 semantic_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 limited BOOLEAN NOT NULL DEFAULT FALSE,
 no_data BOOLEAN NOT NULL DEFAULT FALSE,
 error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 finding_reasons JSON NULL,
 index_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(job_id,student_id),
 INDEX ix_report_member_work(job_id,member_state,student_id),
 FOREIGN KEY(job_id) REFERENCES rhv_report_publication_job(job_id),
 FOREIGN KEY(stored_report_id,stored_revision) REFERENCES rhv_report_student(report_id,revision),
 CONSTRAINT chk_report_member_state CHECK(member_state IN ('pending','working','staged','failed')),
 CONSTRAINT chk_report_member_target CHECK(report_revision BETWEEN 1 AND 9007199254740991 AND attempts>=0
  AND ((member_state='staged' AND stored_report_id IS NOT NULL AND stored_revision IS NOT NULL AND stored_report_id=report_id AND stored_revision=report_revision AND payload_hash IS NOT NULL AND semantic_hash IS NOT NULL)
   OR (member_state<>'staged' AND stored_report_id IS NULL AND stored_revision IS NULL))),
 CONSTRAINT chk_report_member_no_data CHECK(no_data=FALSE OR limited=TRUE)
 ,CONSTRAINT chk_report_member_index CHECK(member_state NOT IN ('staged','failed') OR index_hash IS NOT NULL)
);
