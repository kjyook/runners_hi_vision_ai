CREATE TABLE rhv_access_grant (
    grant_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    grant_kind ENUM('membership', 'student_assignment', 'classroom_assignment') NOT NULL,
    membership_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL UNIQUE,
    assignment_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL UNIQUE,
    account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    role VARCHAR(32) NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    classroom_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    valid_from TIMESTAMP(3) NOT NULL,
    valid_until TIMESTAMP(3) NULL,
    FOREIGN KEY (account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (classroom_id, facility_id) REFERENCES rhv_supervision_classroom(classroom_id, facility_id),
    UNIQUE KEY uq_grant_classroom_teacher (classroom_id, account_id),
    INDEX ix_membership_account (grant_kind, account_id, facility_id, valid_from),
    INDEX ix_grant_facility_student (grant_kind, facility_id, student_id, valid_from),
    CONSTRAINT chk_grant_period CHECK (valid_until IS NULL OR valid_from < valid_until),
    CONSTRAINT chk_grant_scope CHECK (
        (grant_kind = 'membership' AND membership_id IS NOT NULL AND assignment_id IS NULL AND classroom_id IS NULL
            AND role IS NOT NULL AND role IN ('student', 'teacher', 'facility_admin')
            AND (role = 'student') = (student_id IS NOT NULL))
        OR (grant_kind = 'student_assignment' AND assignment_id IS NOT NULL AND membership_id IS NULL
            AND student_id IS NOT NULL AND role IS NULL AND classroom_id IS NULL)
        OR (grant_kind = 'classroom_assignment' AND classroom_id IS NOT NULL AND membership_id IS NULL
            AND assignment_id IS NULL AND student_id IS NULL AND role IS NULL AND valid_until IS NULL)
    )
);

INSERT INTO rhv_access_grant (grant_kind, membership_id, account_id, facility_id, role, student_id, valid_from, valid_until)
SELECT 'membership', membership_id, account_id, facility_id, role, student_id, valid_from, valid_until
FROM rhv_membership;

INSERT INTO rhv_access_grant (grant_kind, assignment_id, account_id, facility_id, student_id, valid_from, valid_until)
SELECT 'student_assignment', assignment_id, teacher_account_id, facility_id, student_id, valid_from, valid_until
FROM rhv_teacher_assignment;

INSERT INTO rhv_access_grant (grant_kind, classroom_id, account_id, facility_id, valid_from)
SELECT 'classroom_assignment', classroom_id, teacher_account_id, facility_id, assigned_at
FROM rhv_supervision_classroom_teacher;

ALTER TABLE rhv_capture_stream_binding DROP FOREIGN KEY rhv_capture_stream_binding_ibfk_4;
ALTER TABLE rhv_capture_stream_binding
    ADD CONSTRAINT fk_capture_stream_membership FOREIGN KEY (membership_id) REFERENCES rhv_access_grant(membership_id);

DROP TABLE rhv_supervision_classroom_teacher;
DROP TABLE rhv_teacher_assignment;
DROP TABLE rhv_membership;
