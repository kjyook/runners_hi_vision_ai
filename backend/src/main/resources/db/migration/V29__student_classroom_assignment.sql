-- A student has at most one current supervision classroom.
-- Invisible columns preserve existing positional inserts and identity-only projections.
ALTER TABLE rhv_student
    ADD COLUMN supervision_classroom_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL INVISIBLE,
    ADD COLUMN supervision_assigned_at TIMESTAMP(3) NULL DEFAULT NULL INVISIBLE,
    ADD INDEX ix_student_supervision_classroom (supervision_classroom_id, facility_id, student_id),
    ADD CONSTRAINT fk_student_supervision_classroom FOREIGN KEY (supervision_classroom_id, facility_id)
        REFERENCES rhv_supervision_classroom(classroom_id, facility_id),
    ADD CONSTRAINT chk_student_supervision_assignment
        CHECK ((supervision_classroom_id IS NULL) = (supervision_assigned_at IS NULL));

UPDATE rhv_student s
JOIN rhv_supervision_classroom_student a
    ON a.student_id = s.student_id AND a.facility_id = s.facility_id
SET s.supervision_classroom_id = a.classroom_id, s.supervision_assigned_at = a.assigned_at;

DROP TABLE rhv_supervision_classroom_student;
