-- Sparse interval selections only; raw capture/observation/audit ledgers are untouched.
-- Lock order: current directory/session/device -> student/day -> selection -> individual asset.
CREATE TABLE rhv_interval_evidence_day (
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(facility_id,student_id,service_date)
);
CREATE TABLE rhv_interval_evidence_selection (
 permit_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 capture_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 evidence_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 episode_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 reason VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 time_bucket BIGINT NOT NULL,
 fence BIGINT NOT NULL,
 expires_at_ms BIGINT NOT NULL,
 state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 asset_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
 permit_json TEXT NOT NULL,
 policy_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 CONSTRAINT chk_interval_evidence_json CHECK(JSON_VALID(permit_json)),
 CONSTRAINT chk_interval_evidence_state CHECK(state IN ('reserved','uploading','released','succeeded')),
 CONSTRAINT chk_interval_evidence_asset CHECK((state='succeeded' AND asset_id IS NOT NULL) OR (state<>'succeeded' AND asset_id IS NULL)),
 CONSTRAINT chk_interval_evidence_fence CHECK(fence>=1),
 FOREIGN KEY(asset_id) REFERENCES rhv_evidence_asset(asset_id),
 UNIQUE KEY uq_interval_evidence_capture(facility_id,student_id,service_date,capture_id),
 INDEX ix_interval_evidence_day(facility_id,student_id,service_date,state),
 INDEX ix_interval_evidence_asset(asset_id)
);
