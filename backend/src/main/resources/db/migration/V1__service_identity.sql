CREATE TABLE rhv_directory_version (
    singleton INT NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL,
    CONSTRAINT chk_directory_singleton CHECK (singleton = 1 AND revision > 0)
);
INSERT INTO rhv_directory_version VALUES (1, 1);
CREATE TABLE rhv_account (
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    login_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    password_hash VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) NOT NULL,
    auth_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMP(3) NOT NULL,
    CONSTRAINT chk_account_status CHECK (status IN ('active', 'disabled')),
    CONSTRAINT chk_account_auth_version CHECK (auth_version > 0)
);
CREATE TABLE rhv_facility (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    display_name VARCHAR(200) NOT NULL,
    status VARCHAR(16) NOT NULL,
    CONSTRAINT chk_facility_status CHECK (status IN ('active', 'disabled'))
);
CREATE TABLE rhv_student (
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    display_name VARCHAR(200) NOT NULL,
    status VARCHAR(16) NOT NULL,
    UNIQUE KEY uq_student_facility (student_id, facility_id),
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id),
    CONSTRAINT chk_student_status CHECK (status IN ('active', 'inactive'))
);
CREATE TABLE rhv_membership (
    membership_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    role VARCHAR(32) NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    valid_from TIMESTAMP(3) NOT NULL,
    valid_until TIMESTAMP(3) NULL,
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_membership_role CHECK (role IN ('student', 'teacher', 'facility_admin')),
    CONSTRAINT chk_membership_student CHECK ((role = 'student' AND student_id IS NOT NULL) OR (role <> 'student' AND student_id IS NULL)),
    CONSTRAINT chk_membership_period CHECK (valid_until IS NULL OR valid_from < valid_until),
    INDEX ix_membership_account (account_id, facility_id, valid_from)
);
CREATE TABLE rhv_teacher_assignment (
    assignment_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    teacher_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    valid_from TIMESTAMP(3) NOT NULL,
    valid_until TIMESTAMP(3) NULL,
    FOREIGN KEY (teacher_account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_assignment_period CHECK (valid_until IS NULL OR valid_from < valid_until),
    INDEX ix_assignment_teacher (teacher_account_id, facility_id, valid_from)
);
