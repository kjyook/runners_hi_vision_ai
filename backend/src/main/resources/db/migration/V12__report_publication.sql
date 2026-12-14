-- Immutable report revisions and selected-photo metadata only. No image bytes/paths or raw-photo TTL.
-- Lock order: directory/facility -> intake watermark -> facility/day mutex -> report rows.
CREATE TABLE rhv_report_day (
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 latest_revision BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(facility_id,service_date),
 FOREIGN KEY(facility_id) REFERENCES rhv_facility(facility_id),
 CONSTRAINT chk_report_latest CHECK(latest_revision >= 0)
);
CREATE TABLE rhv_report_bundle (
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 revision BIGINT NOT NULL,
 facility_report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 policy_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 semantic_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 data_cutoff_ms BIGINT NOT NULL,
 published_at_ms BIGINT NOT NULL,
 record_json LONGTEXT NOT NULL,
 PRIMARY KEY(facility_id,service_date,revision),
 FOREIGN KEY(facility_id,service_date) REFERENCES rhv_report_day(facility_id,service_date),
 CONSTRAINT chk_report_bundle_revision CHECK(revision > 0),
 CONSTRAINT chk_report_bundle_json CHECK(JSON_VALID(record_json))
);
CREATE TABLE rhv_report_student (
 report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 revision BIGINT NOT NULL,
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 facility_revision BIGINT NOT NULL,
 student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 record_json LONGTEXT NOT NULL,
 PRIMARY KEY(report_id,revision),
 UNIQUE KEY uq_report_student_scope(facility_id,service_date,facility_revision,student_id),
 FOREIGN KEY(facility_id,service_date,facility_revision) REFERENCES rhv_report_bundle(facility_id,service_date,revision),
 CONSTRAINT chk_report_student_revision CHECK(revision > 0),
 CONSTRAINT chk_report_student_json CHECK(JSON_VALID(record_json))
);
CREATE TABLE rhv_report_slot (
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 slot VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 facility_revision BIGINT NOT NULL,
 record_json LONGTEXT NOT NULL,
 PRIMARY KEY(facility_id,service_date,slot),
 FOREIGN KEY(facility_id,service_date,facility_revision) REFERENCES rhv_report_bundle(facility_id,service_date,revision),
 CONSTRAINT chk_report_slot CHECK(slot IN ('first_22','supplement_02')),
 CONSTRAINT chk_report_slot_json CHECK(JSON_VALID(record_json))
);
CREATE TABLE rhv_report_evidence_selection (
 work_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 facility_revision BIGINT NOT NULL,
 record_json LONGTEXT NOT NULL,
 UNIQUE KEY uq_report_selection_revision(facility_id,service_date,facility_revision),
 FOREIGN KEY(facility_id,service_date,facility_revision) REFERENCES rhv_report_bundle(facility_id,service_date,revision),
 CONSTRAINT chk_report_selection_json CHECK(JSON_VALID(record_json))
);
CREATE TABLE rhv_report_evidence_intent (
 intent_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 facility_revision BIGINT NOT NULL,
 report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 report_revision BIGINT NOT NULL,
 student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 evidence_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'pending',
 request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
 attempts BIGINT NOT NULL DEFAULT 0,
 attempted_at_ms BIGINT NULL,
 record_json LONGTEXT NOT NULL,
 FOREIGN KEY(facility_id,service_date,facility_revision) REFERENCES rhv_report_bundle(facility_id,service_date,revision),
 FOREIGN KEY(report_id,report_revision) REFERENCES rhv_report_student(report_id,revision),
 UNIQUE KEY uq_report_intent_binding(report_id,report_revision,student_id,evidence_id,content_hash),
 INDEX ix_report_pending(facility_id,service_date,state),
 INDEX ix_report_selected(report_id,report_revision,capture_id,evidence_id,content_hash),
 CONSTRAINT chk_report_intent_state CHECK(state IN ('pending','request_registered','unavailable')),
 CONSTRAINT chk_report_intent_request CHECK((state='request_registered' AND request_id IS NOT NULL) OR (state<>'request_registered' AND request_id IS NULL)),
 CONSTRAINT chk_report_intent_attempt CHECK(attempts >= 0 AND ((attempts=0 AND attempted_at_ms IS NULL) OR (attempts>0 AND attempted_at_ms IS NOT NULL))),
 CONSTRAINT chk_report_intent_json CHECK(JSON_VALID(record_json))
);
