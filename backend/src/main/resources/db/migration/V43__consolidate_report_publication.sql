-- Day coordination, published bundles, deadlines and job progress share the publication store.
CREATE TABLE rhv_report_publication (
    row_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    latest_revision BIGINT NOT NULL DEFAULT 0,
    roster_unavailable BOOLEAN NOT NULL DEFAULT FALSE,
    writer_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'raw-full-v1',
    active_job_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    revision BIGINT NULL,
    facility_report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    policy_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    semantic_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    data_cutoff_ms BIGINT NULL,
    published_at_ms BIGINT NULL,
    record_json LONGTEXT NULL,
    storage_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'raw-full-v1',
    publication_state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'committed',
    semantic_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'legacy-raw-v1',
    summary_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    slot VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    facility_revision BIGINT NULL,
    job_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    candidate_revision BIGINT NULL,
    snapshot_json LONGTEXT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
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
    outcome VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    result_revision BIGINT NULL,
    last_error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    record_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
        (CASE WHEN job_id IS NOT NULL THEN 'job' WHEN revision IS NOT NULL THEN 'bundle'
              WHEN slot IS NOT NULL THEN 'slot' ELSE 'day' END) STORED,
    record_key VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
        (COALESCE(CAST(revision AS CHAR),slot,'')) STORED,
    owner_day_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
        (CASE WHEN revision IS NOT NULL OR job_id IS NOT NULL THEN 'day' END) STORED,
    owner_day_key VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
        (CASE WHEN revision IS NOT NULL OR job_id IS NOT NULL THEN '' END) STORED,
    UNIQUE KEY uq_report_publication_role (facility_id,service_date,record_kind,record_key),
    UNIQUE KEY uq_report_publication_revision (facility_id,service_date,revision),
    UNIQUE KEY uq_report_publication_job_id (job_id),
    UNIQUE KEY uq_report_publication_candidate (facility_id,service_date,candidate_revision),
    INDEX ix_report_publication_kind_date (record_kind,service_date,facility_id),
    INDEX ix_report_publication_poll (status,lease_until_ms,job_id),
    INDEX ix_report_publication_split(storage_kind,publication_state,summary_hash,service_date,facility_id,revision),
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id),
    CHECK (record_kind<>'day' OR (
        latest_revision>=0 AND (latest_revision=0 OR roster_unavailable=FALSE)
        AND writer_kind IN ('raw-full-v1','bounded-v1')
    )),
    CHECK (record_kind<>'bundle' OR (
        revision>0 AND facility_report_id IS NOT NULL AND policy_hash IS NOT NULL AND semantic_hash IS NOT NULL
        AND data_cutoff_ms IS NOT NULL AND record_json IS NOT NULL AND JSON_VALID(record_json)
        AND storage_kind IN ('raw-full-v1','bounded-manifest-v1')
        AND ((publication_state='committed' AND published_at_ms IS NOT NULL) OR
             (storage_kind='bounded-manifest-v1' AND publication_state IN ('staging','abandoned') AND published_at_ms IS NULL))
    )),
    CHECK (slot IS NULL OR slot IN ('first_22','supplement_02')),
    CHECK (record_kind<>'slot' OR (facility_revision IS NOT NULL AND record_json IS NOT NULL AND JSON_VALID(record_json))),
    CHECK (record_kind<>'job' OR (
        slot IS NOT NULL AND candidate_revision IS NOT NULL AND candidate_revision BETWEEN 1 AND 9007199254740991
        AND status IS NOT NULL AND status IN ('snapshotting','running','finishing','completed','failed')
        AND snapshot_json IS NOT NULL AND JSON_VALID(snapshot_json)
        AND fence>=1 AND attempts>=1 AND ((owner_token IS NULL) = (lease_until_ms IS NULL))
        AND member_count>=0 AND staged_count>=0 AND failed_count>=0 AND staged_count+failed_count<=member_count
        AND limited_count BETWEEN 0 AND staged_count AND no_data_count BETWEEN 0 AND limited_count
    ))
);

INSERT INTO rhv_report_publication
    (facility_id,service_date,latest_revision,roster_unavailable,writer_kind,active_job_id)
SELECT facility_id,service_date,latest_revision,roster_unavailable,writer_kind,active_job_id FROM rhv_report_day;

INSERT INTO rhv_report_publication
    (facility_id,service_date,revision,facility_report_id,policy_hash,semantic_hash,data_cutoff_ms,published_at_ms,
     record_json,storage_kind,publication_state,semantic_version,summary_hash)
SELECT facility_id,service_date,revision,facility_report_id,policy_hash,semantic_hash,data_cutoff_ms,published_at_ms,
       record_json,storage_kind,publication_state,semantic_version,summary_hash FROM rhv_report_bundle;

INSERT INTO rhv_report_publication (facility_id,service_date,slot,facility_revision,record_json)
SELECT facility_id,service_date,slot,facility_revision,record_json FROM rhv_report_slot;

INSERT INTO rhv_report_publication
    (job_id,facility_id,service_date,slot,candidate_revision,snapshot_json,status,owner_token,fence,lease_until_ms,
     attempts,roster_cursor,roster_sealed,member_count,staged_count,failed_count,limited_count,no_data_count,
     semantic_hash,outcome,result_revision,last_error_code)
SELECT job_id,facility_id,service_date,slot,candidate_revision,snapshot_json,status,owner_token,fence,lease_until_ms,
       attempts,roster_cursor,roster_sealed,member_count,staged_count,failed_count,limited_count,no_data_count,
       semantic_hash,outcome,result_revision,last_error_code FROM rhv_report_publication_job;

ALTER TABLE rhv_report_publication
    ADD CONSTRAINT fk_report_publication_day FOREIGN KEY (facility_id,service_date,owner_day_kind,owner_day_key)
        REFERENCES rhv_report_publication(facility_id,service_date,record_kind,record_key),
    ADD CONSTRAINT fk_report_publication_slot_bundle FOREIGN KEY (facility_id,service_date,facility_revision)
        REFERENCES rhv_report_publication(facility_id,service_date,revision);

ALTER TABLE rhv_report_student
    DROP FOREIGN KEY rhv_report_student_ibfk_1,
    ADD CONSTRAINT fk_report_student_publication FOREIGN KEY (facility_id,service_date,facility_revision)
        REFERENCES rhv_report_publication(facility_id,service_date,revision);
ALTER TABLE rhv_report_publication_member
    DROP FOREIGN KEY rhv_report_publication_member_ibfk_1,
    ADD CONSTRAINT fk_report_member_publication FOREIGN KEY (job_id) REFERENCES rhv_report_publication(job_id);
ALTER TABLE rhv_report_evidence_selection
    DROP FOREIGN KEY rhv_report_evidence_selection_ibfk_1,
    ADD CONSTRAINT fk_report_evidence_selection_publication FOREIGN KEY (facility_id,service_date,facility_revision)
        REFERENCES rhv_report_publication(facility_id,service_date,revision);
ALTER TABLE rhv_report_evidence_intent
    DROP FOREIGN KEY rhv_report_evidence_intent_ibfk_1,
    ADD CONSTRAINT fk_report_evidence_intent_publication FOREIGN KEY (facility_id,service_date,facility_revision)
        REFERENCES rhv_report_publication(facility_id,service_date,revision);

DROP TABLE rhv_report_slot, rhv_report_publication_job, rhv_report_bundle, rhv_report_day;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_report_day AS
SELECT facility_id,service_date,latest_revision,roster_unavailable,writer_kind,active_job_id
FROM rhv_report_publication WHERE record_kind='day' WITH CHECK OPTION;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_report_bundle AS
SELECT facility_id,service_date,revision,facility_report_id,policy_hash,semantic_hash,data_cutoff_ms,published_at_ms,
       record_json,storage_kind,publication_state,semantic_version,summary_hash
FROM rhv_report_publication WHERE record_kind='bundle' WITH CHECK OPTION;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_report_slot AS
SELECT facility_id,service_date,slot,facility_revision,record_json
FROM rhv_report_publication WHERE record_kind='slot' WITH CHECK OPTION;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_report_publication_job AS
SELECT job_id,facility_id,service_date,slot,candidate_revision,snapshot_json,status,owner_token,fence,lease_until_ms,
       attempts,roster_cursor,roster_sealed,member_count,staged_count,failed_count,limited_count,no_data_count,
       semantic_hash,outcome,result_revision,last_error_code
FROM rhv_report_publication WHERE record_kind='job' WITH CHECK OPTION;
