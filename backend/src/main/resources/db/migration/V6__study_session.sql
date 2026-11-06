-- One durable ledger for server commands and future generic session-event revisions.
-- Image retention never cascades into session history.
CREATE TABLE rhv_study_state (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    record_json JSON NOT NULL,
    PRIMARY KEY (facility_id, student_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_study_state_revision CHECK (revision BETWEEN 1 AND 9007199254740991)
);
CREATE TABLE rhv_session_event_identity (
    event_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence BIGINT NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    provenance VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    UNIQUE KEY uq_session_event_position (session_id, sequence),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    CONSTRAINT chk_session_event_sequence CHECK (sequence BETWEEN 1 AND 9007199254740991),
    CONSTRAINT chk_session_event_provenance CHECK (provenance IN ('study_command', 'observation_intake')),
    INDEX ix_session_event_scope (facility_id, student_id, provenance)
);
CREATE TABLE rhv_session_event_revision (
    event_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_revision BIGINT NOT NULL,
    occurred_at_ms BIGINT NOT NULL,
    received_at_ms BIGINT NOT NULL,
    record_json JSON NOT NULL,
    PRIMARY KEY (event_id, event_revision),
    FOREIGN KEY (event_id) REFERENCES rhv_session_event_identity(event_id),
    CONSTRAINT chk_session_event_revision CHECK (event_revision BETWEEN 1 AND 9007199254740991),
    INDEX ix_session_event_cutoff (received_at_ms, event_id, event_revision)
);
CREATE TABLE rhv_study_command (
    command_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    applied_revision BIGINT NOT NULL,
    event_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    event_revision BIGINT NOT NULL,
    record_json JSON NOT NULL,
    UNIQUE KEY uq_study_command_revision (facility_id, student_id, applied_revision),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    FOREIGN KEY (event_id, event_revision) REFERENCES rhv_session_event_revision(event_id, event_revision),
    CONSTRAINT chk_study_command_revision CHECK (applied_revision BETWEEN 1 AND 9007199254740991 AND event_revision = 1)
);
