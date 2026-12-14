-- Student report, details and preparation records use one store; confirmations remain independent.
CREATE TABLE rhv_report_student_data (
    row_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    service_date CHAR(10) CHARACTER SET ascii COLLATE ascii_bin NULL,
    facility_revision BIGINT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    record_json LONGTEXT NULL,
    payload_schema VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'legacy-report-v1',
    source_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'raw-observations-v1',
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    summary_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    detail_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    detail_json LONGTEXT NULL,
    job_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    roster_json JSON NULL,
    supersedes_json JSON NULL,
    member_state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'pending',
    work_fence BIGINT NULL,
    attempts INT NOT NULL DEFAULT 0,
    stored_report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    stored_revision BIGINT NULL,
    member_source_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    semantic_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    limited BOOLEAN NOT NULL DEFAULT FALSE,
    no_data BOOLEAN NOT NULL DEFAULT FALSE,
    error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    finding_reasons JSON NULL,
    index_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    record_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
        (CASE WHEN job_id IS NOT NULL THEN 'member' WHEN detail_json IS NOT NULL THEN 'detail' ELSE 'student' END) STORED,
    public_report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
        (CASE WHEN job_id IS NULL AND detail_json IS NULL THEN report_id END) STORED,
    public_revision BIGINT GENERATED ALWAYS AS
        (CASE WHEN job_id IS NULL AND detail_json IS NULL THEN revision END) STORED,
    detail_report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
        (CASE WHEN detail_json IS NOT NULL THEN report_id END) STORED,
    detail_revision BIGINT GENERATED ALWAYS AS
        (CASE WHEN detail_json IS NOT NULL THEN revision END) STORED,
    UNIQUE KEY uq_student_reports_public (public_report_id,public_revision),
    UNIQUE KEY uq_student_reports_scope (facility_id,service_date,facility_revision,student_id),
    UNIQUE KEY uq_student_reports_detail (detail_report_id,detail_revision),
    UNIQUE KEY uq_student_reports_member (job_id,student_id),
    INDEX ix_student_reports_lookup(record_kind,report_id,revision),
    INDEX ix_student_reports_member(job_id,member_state,student_id),
    INDEX ix_student_reports_retention(service_date,facility_id,report_id,revision),
    INDEX ix_student_reports_split(payload_schema,summary_hash,report_id,revision),
    FOREIGN KEY (facility_id,service_date,facility_revision)
        REFERENCES rhv_report_publication(facility_id,service_date,revision),
    FOREIGN KEY (job_id) REFERENCES rhv_report_publication(job_id),
    CHECK (revision>0),
    CHECK (record_kind<>'student' OR (
        facility_id IS NOT NULL AND service_date IS NOT NULL AND facility_revision IS NOT NULL
        AND student_id IS NOT NULL AND record_json IS NOT NULL AND JSON_VALID(record_json)
        AND ((payload_schema='legacy-report-v1' AND source_kind='raw-observations-v1') OR
             (payload_schema='bounded-student-payload-v1' AND payload_hash IS NOT NULL
                AND source_kind IN ('raw-observations-v1','interval-v1','no-data-v1','mixed-unsupported-v1')))
    )),
    CHECK (record_kind<>'detail' OR JSON_VALID(detail_json)),
    CHECK (record_kind<>'member' OR (
        student_id IS NOT NULL AND roster_json IS NOT NULL
        AND revision BETWEEN 1 AND 9007199254740991 AND attempts>=0
        AND member_state IN ('pending','working','staged','failed')
        AND ((member_state='staged' AND stored_report_id IS NOT NULL AND stored_revision IS NOT NULL
                AND stored_report_id=report_id AND stored_revision=revision AND payload_hash IS NOT NULL AND semantic_hash IS NOT NULL)
             OR (member_state<>'staged' AND stored_report_id IS NULL AND stored_revision IS NULL))
        AND (no_data=FALSE OR limited=TRUE) AND (member_state NOT IN ('staged','failed') OR index_hash IS NOT NULL)
    ))
);

INSERT INTO rhv_report_student_data
    (report_id,revision,facility_id,service_date,facility_revision,student_id,record_json,
     payload_schema,source_kind,payload_hash,summary_hash,detail_hash)
SELECT report_id,revision,facility_id,service_date,facility_revision,student_id,record_json,
       payload_schema,source_kind,payload_hash,summary_hash,detail_hash
FROM rhv_report_student;

INSERT INTO rhv_report_student_data (report_id,revision,detail_json)
SELECT report_id,revision,detail_json FROM rhv_report_student_detail;

INSERT INTO rhv_report_student_data
    (job_id,student_id,roster_json,report_id,revision,supersedes_json,member_state,work_fence,attempts,
     stored_report_id,stored_revision,member_source_kind,payload_hash,semantic_hash,limited,no_data,error_code,finding_reasons,index_hash)
SELECT job_id,student_id,roster_json,report_id,report_revision,supersedes_json,member_state,work_fence,attempts,
       stored_report_id,stored_revision,source_kind,payload_hash,semantic_hash,limited,no_data,error_code,finding_reasons,index_hash
FROM rhv_report_publication_member;

-- Detail and members are cleared before report rows by the existing retention transaction.
ALTER TABLE rhv_report_student_data
    ADD CONSTRAINT fk_student_reports_detail_parent FOREIGN KEY (detail_report_id,detail_revision)
        REFERENCES rhv_report_student_data(public_report_id,public_revision),
    ADD CONSTRAINT fk_student_reports_member_parent FOREIGN KEY (stored_report_id,stored_revision)
        REFERENCES rhv_report_student_data(public_report_id,public_revision);

ALTER TABLE rhv_report_confirmation
    DROP FOREIGN KEY rhv_report_confirmation_ibfk_1,
    ADD CONSTRAINT fk_report_confirmation_public FOREIGN KEY (report_id,report_revision)
        REFERENCES rhv_report_student_data(public_report_id,public_revision);
ALTER TABLE rhv_report_evidence_intent
    DROP FOREIGN KEY rhv_report_evidence_intent_ibfk_2,
    ADD CONSTRAINT fk_report_intent_public FOREIGN KEY (report_id,report_revision)
        REFERENCES rhv_report_student_data(public_report_id,public_revision);

DROP TABLE rhv_report_publication_member, rhv_report_student_detail, rhv_report_student;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_report_student AS
SELECT report_id,revision,facility_id,service_date,facility_revision,student_id,record_json,
       payload_schema,source_kind,payload_hash,summary_hash,detail_hash
FROM rhv_report_student_data WHERE record_kind='student' WITH CHECK OPTION;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_report_student_detail AS
SELECT report_id,revision,detail_json
FROM rhv_report_student_data WHERE record_kind='detail' WITH CHECK OPTION;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW rhv_report_publication_member AS
SELECT job_id,student_id,roster_json,report_id,revision AS report_revision,supersedes_json,member_state,work_fence,attempts,
       stored_report_id,stored_revision,member_source_kind AS source_kind,payload_hash,semantic_hash,limited,no_data,
       error_code,finding_reasons,index_hash
FROM rhv_report_student_data WHERE record_kind='member' WITH CHECK OPTION;
