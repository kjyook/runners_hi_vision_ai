-- Registration identities are historical; expiry does not rewrite captures or student ownership.
CREATE TABLE rhv_device_enrollment (
    enrollment_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    secret_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    created_at TIMESTAMP(3) NOT NULL,
    expires_at TIMESTAMP(3) NOT NULL,
    revoked_at TIMESTAMP(3) NULL,
    CONSTRAINT chk_device_enrollment_period CHECK (created_at < expires_at AND (revoked_at IS NULL OR revoked_at >= created_at)),
    INDEX ix_device_enrollment_expiry (expires_at)
);
CREATE TABLE rhv_device_registration (
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    enrollment_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    registration_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    registered_at TIMESTAMP(3) NOT NULL,
    expires_at TIMESTAMP(3) NOT NULL,
    revoked_at TIMESTAMP(3) NULL,
    FOREIGN KEY (enrollment_id) REFERENCES rhv_device_enrollment(enrollment_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    UNIQUE KEY uq_device_registration_request (account_id, registration_request_id),
    CONSTRAINT chk_device_registration_revision CHECK (revision BETWEEN 1 AND 9007199254740991),
    CONSTRAINT chk_device_registration_period CHECK (registered_at < expires_at AND (revoked_at IS NULL OR revoked_at >= registered_at)),
    INDEX ix_device_registration_scope (enrollment_id, account_id, facility_id, student_id),
    INDEX ix_device_registration_owner (account_id, expires_at)
);
CREATE TABLE rhv_device_connection (
    connection_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_version BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    connected_at TIMESTAMP(3) NOT NULL,
    expires_at TIMESTAMP(3) NOT NULL,
    disconnected_at TIMESTAMP(3) NULL,
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    UNIQUE KEY uq_device_connection_session (device_id, auth_session_key),
    CONSTRAINT chk_device_connection_version CHECK (auth_version > 0 AND revision BETWEEN 1 AND 9007199254740991),
    CONSTRAINT chk_device_connection_period CHECK (connected_at < expires_at AND (disconnected_at IS NULL OR disconnected_at >= connected_at)),
    INDEX ix_device_connection_expiry (expires_at)
);
CREATE TABLE rhv_device_receipt (
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payload_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at TIMESTAMP(3) NOT NULL,
    expires_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (account_id, request_id),
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (device_id) REFERENCES rhv_device_registration(device_id),
    CONSTRAINT chk_device_receipt_operation CHECK (operation IN ('register','connect','disconnect','revoke')),
    CONSTRAINT chk_device_receipt_period CHECK (created_at < expires_at),
    INDEX ix_device_receipt_expiry (expires_at)
);
