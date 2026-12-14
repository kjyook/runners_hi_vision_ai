-- Immutable server-issued stream receipts. Photo retention never cascades into this ledger.
CREATE TABLE rhv_capture_stream_binding (
    capture_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    binding_revision VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_revision BIGINT NOT NULL,
    membership_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    connection_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    connection_revision BIGINT NOT NULL,
    opening_command_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    opening_event_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    opening_event_revision BIGINT NOT NULL,
    issued_at_ms BIGINT NOT NULL,
    valid_until_ms BIGINT NOT NULL,
    record_json JSON NOT NULL,
    payload_stream_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.binding.captureStreamId'))) STORED,
    payload_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.accountId'))) STORED,
    payload_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.request.requestId'))) STORED,
    UNIQUE KEY uq_capture_stream_request (account_id,request_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id,facility_id) REFERENCES rhv_student(student_id,facility_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    FOREIGN KEY (membership_id) REFERENCES rhv_membership(membership_id),
    FOREIGN KEY (opening_command_id) REFERENCES rhv_study_command(command_id),
    FOREIGN KEY (opening_event_id,opening_event_revision) REFERENCES rhv_session_event_revision(event_id,event_revision),
    CONSTRAINT chk_capture_stream_revision CHECK (session_revision BETWEEN 1 AND 9007199254740991 AND connection_revision BETWEEN 1 AND 9007199254740991 AND opening_event_revision=1),
    CONSTRAINT chk_capture_stream_period CHECK (issued_at_ms<valid_until_ms),
    INDEX ix_capture_stream_scope (facility_id,student_id,session_id,session_revision),
    INDEX ix_capture_stream_connection (connection_id,connection_revision),
    INDEX ix_capture_stream_expiry (valid_until_ms),
    INDEX ix_capture_stream_payload_id (payload_stream_id),
    INDEX ix_capture_stream_payload_request (payload_account_id,payload_request_id)
);

-- No live-row/device/session FK: legitimate connection cleanup and account history survive independently.
-- OLD snapshots are retained when a mutable V5 connection is renewed, disconnected or deleted.
CREATE TABLE rhv_device_connection_epoch (
    connection_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_version BIGINT NOT NULL,
    connected_at_ms BIGINT NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    disconnected_at_ms BIGINT NULL,
    closed_at_ms BIGINT NOT NULL,
    PRIMARY KEY (connection_id,revision),
    CONSTRAINT chk_connection_epoch_version CHECK (revision BETWEEN 1 AND 9007199254740991 AND auth_version>0),
    CONSTRAINT chk_connection_epoch_period CHECK (connected_at_ms<expires_at_ms AND closed_at_ms>=connected_at_ms AND closed_at_ms<=expires_at_ms AND (disconnected_at_ms IS NULL OR disconnected_at_ms>=connected_at_ms)),
    INDEX ix_connection_epoch_device (device_id,connection_id)
);

-- One SQL statement per trigger: Flyway does not need a client-side DELIMITER command.
CREATE TRIGGER rhv_archive_connection_update AFTER UPDATE ON rhv_device_connection FOR EACH ROW
INSERT INTO rhv_device_connection_epoch(connection_id,revision,device_id,auth_session_key,auth_version,connected_at_ms,expires_at_ms,disconnected_at_ms,closed_at_ms)
VALUES (OLD.connection_id,OLD.revision,OLD.device_id,OLD.auth_session_key,OLD.auth_version,
    CAST(UNIX_TIMESTAMP(OLD.connected_at)*1000 AS SIGNED),CAST(UNIX_TIMESTAMP(OLD.expires_at)*1000 AS SIGNED),
    CAST(UNIX_TIMESTAMP(OLD.disconnected_at)*1000 AS SIGNED),
    LEAST(CAST(UNIX_TIMESTAMP(OLD.expires_at)*1000 AS SIGNED),
        COALESCE(CAST(UNIX_TIMESTAMP(OLD.disconnected_at)*1000 AS SIGNED),CAST(UNIX_TIMESTAMP(OLD.expires_at)*1000 AS SIGNED)),
        COALESCE(CAST(UNIX_TIMESTAMP(NEW.disconnected_at)*1000 AS SIGNED),CAST(UNIX_TIMESTAMP(OLD.expires_at)*1000 AS SIGNED)),
        CASE WHEN (NEW.revision>OLD.revision AND NEW.disconnected_at IS NULL) OR NOT (NEW.connected_at<=>OLD.connected_at)
            THEN CAST(UNIX_TIMESTAMP(NEW.connected_at)*1000 AS SIGNED) ELSE CAST(UNIX_TIMESTAMP(OLD.expires_at)*1000 AS SIGNED) END,
        CAST(UNIX_TIMESTAMP(NEW.expires_at)*1000 AS SIGNED)))
ON DUPLICATE KEY UPDATE closed_at_ms=LEAST(closed_at_ms,VALUES(closed_at_ms));

CREATE TRIGGER rhv_archive_connection_delete AFTER DELETE ON rhv_device_connection FOR EACH ROW
INSERT INTO rhv_device_connection_epoch(connection_id,revision,device_id,auth_session_key,auth_version,connected_at_ms,expires_at_ms,disconnected_at_ms,closed_at_ms)
VALUES (OLD.connection_id,OLD.revision,OLD.device_id,OLD.auth_session_key,OLD.auth_version,
    CAST(UNIX_TIMESTAMP(OLD.connected_at)*1000 AS SIGNED),CAST(UNIX_TIMESTAMP(OLD.expires_at)*1000 AS SIGNED),
    CAST(UNIX_TIMESTAMP(OLD.disconnected_at)*1000 AS SIGNED),
    LEAST(CAST(UNIX_TIMESTAMP(OLD.expires_at)*1000 AS SIGNED),COALESCE(CAST(UNIX_TIMESTAMP(OLD.disconnected_at)*1000 AS SIGNED),CAST(UNIX_TIMESTAMP(OLD.expires_at)*1000 AS SIGNED))))
ON DUPLICATE KEY UPDATE closed_at_ms=LEAST(closed_at_ms,VALUES(closed_at_ms));
