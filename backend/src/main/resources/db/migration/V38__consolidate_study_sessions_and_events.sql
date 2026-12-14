CREATE TABLE rhv_study_session (
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NULL,
    record_json JSON NULL,
    is_current BOOLEAN NOT NULL DEFAULT FALSE,
    plan_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    subject_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    session_type VARCHAR(16) NULL,
    linked_at TIMESTAMP(3) NULL,
    current_facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN is_current THEN facility_id END) STORED,
    current_student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN is_current THEN student_id END) STORED,
    UNIQUE KEY uq_study_session_current (current_facility_id,current_student_id),
    KEY ix_study_session_owner (facility_id,student_id,session_id),
    FOREIGN KEY (student_id,facility_id) REFERENCES rhv_student(student_id,facility_id),
    FOREIGN KEY (plan_id) REFERENCES rhv_nav_study_plan(plan_id),
    FOREIGN KEY (subject_id) REFERENCES rhv_nav_subject(subject_id),
    CONSTRAINT chk_study_session_state CHECK ((revision IS NULL AND record_json IS NULL AND NOT is_current)
        OR (revision IS NOT NULL AND revision BETWEEN 1 AND 9007199254740991 AND record_json IS NOT NULL)),
    CONSTRAINT chk_study_session_link CHECK ((session_type IS NULL AND plan_id IS NULL AND subject_id IS NULL AND linked_at IS NULL)
        OR (session_type IS NOT NULL AND session_type IN ('SELF_STUDY','CLASS') AND linked_at IS NOT NULL))
);

INSERT INTO rhv_study_session(session_id,facility_id,student_id,revision,record_json,is_current)
SELECT session_id,facility_id,student_id,revision,record_json,TRUE FROM rhv_study_state;
INSERT INTO rhv_study_session(session_id,facility_id,student_id)
SELECT DISTINCT e.session_id,e.facility_id,e.student_id
FROM rhv_session_event_identity e LEFT JOIN rhv_study_session s
    ON s.session_id=e.session_id AND s.facility_id=e.facility_id AND s.student_id=e.student_id
WHERE s.session_id IS NULL;
INSERT INTO rhv_study_session(session_id,facility_id,student_id,plan_id,subject_id,session_type,linked_at)
SELECT l.session_id,l.facility_id,l.student_id,l.plan_id,l.subject_id,l.session_type,l.linked_at
FROM rhv_nav_session_link l LEFT JOIN rhv_study_session s
    ON s.session_id=l.session_id AND s.facility_id=l.facility_id AND s.student_id=l.student_id
WHERE s.session_id IS NULL;
UPDATE rhv_study_session s JOIN rhv_nav_session_link l USING (session_id,facility_id,student_id)
SET s.plan_id=l.plan_id,s.subject_id=l.subject_id,s.session_type=l.session_type,s.linked_at=l.linked_at;

CREATE TABLE rhv_study_event (
    event_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_revision BIGINT NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence BIGINT NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    provenance VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at_ms BIGINT NOT NULL,
    received_at_ms BIGINT NOT NULL,
    record_json JSON NOT NULL,
    report_source_seq BIGINT NOT NULL AUTO_INCREMENT,
    command_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    command_device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    applied_revision BIGINT NULL,
    command_json JSON NULL,
    command_sequence BIGINT GENERATED ALWAYS AS (CASE WHEN provenance='study_command' THEN sequence END) STORED,
    PRIMARY KEY (event_id,event_revision),
    UNIQUE KEY uq_study_event_report_source (report_source_seq),
    UNIQUE KEY uq_study_event_command (command_id),
    UNIQUE KEY uq_study_event_position (session_id,command_sequence),
    UNIQUE KEY uq_study_event_applied_revision (facility_id,student_id,applied_revision),
    FOREIGN KEY (session_id) REFERENCES rhv_study_session(session_id),
    FOREIGN KEY (student_id,facility_id) REFERENCES rhv_student(student_id,facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (command_device_id) REFERENCES rhv_device_registration(device_id),
    CONSTRAINT chk_study_event_version CHECK (sequence BETWEEN 1 AND 9007199254740991 AND event_revision BETWEEN 1 AND 9007199254740991),
    CONSTRAINT chk_study_event_origin CHECK (
        (provenance='study_command' AND event_revision=1 AND command_id IS NOT NULL AND account_id IS NOT NULL
            AND command_device_id IS NOT NULL AND applied_revision IS NOT NULL AND applied_revision BETWEEN 1 AND 9007199254740991 AND command_json IS NOT NULL)
        OR (provenance='observation_intake' AND command_id IS NULL AND account_id IS NULL AND command_device_id IS NULL AND applied_revision IS NULL AND command_json IS NULL)
    ),
    INDEX ix_study_event_scope (facility_id,student_id,provenance,occurred_at_ms),
    INDEX ix_study_event_session (session_id,sequence,event_revision),
    INDEX ix_study_event_cutoff (received_at_ms,event_id,event_revision)
);

INSERT INTO rhv_study_event
(event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,provenance,occurred_at_ms,received_at_ms,
 record_json,report_source_seq,command_id,account_id,command_device_id,applied_revision,command_json)
SELECT i.event_id,r.event_revision,i.session_id,i.sequence,i.facility_id,i.student_id,i.device_id,i.provenance,
       r.occurred_at_ms,r.received_at_ms,r.record_json,r.report_source_seq,c.command_id,c.account_id,c.device_id,c.applied_revision,c.record_json
FROM rhv_session_event_identity i LEFT JOIN rhv_session_event_revision r ON r.event_id=i.event_id
LEFT JOIN rhv_study_command c ON c.event_id=r.event_id AND c.event_revision=r.event_revision;

ALTER TABLE rhv_capture_stream_binding
    DROP FOREIGN KEY rhv_capture_stream_binding_ibfk_5,
    DROP FOREIGN KEY rhv_capture_stream_binding_ibfk_6,
    ADD CONSTRAINT fk_capture_stream_command FOREIGN KEY (opening_command_id) REFERENCES rhv_study_event(command_id),
    ADD CONSTRAINT fk_capture_stream_event FOREIGN KEY (opening_event_id,opening_event_revision)
        REFERENCES rhv_study_event(event_id,event_revision);
ALTER TABLE rhv_intake_event_commit
    DROP FOREIGN KEY rhv_intake_event_commit_ibfk_1,
    ADD CONSTRAINT fk_intake_commit_study_event FOREIGN KEY (event_id,event_revision)
        REFERENCES rhv_study_event(event_id,event_revision);

DROP TABLE rhv_nav_session_link;
DROP TABLE rhv_study_state;
DROP TABLE rhv_study_command;
DROP TABLE rhv_session_event_revision;
DROP TABLE rhv_session_event_identity;
