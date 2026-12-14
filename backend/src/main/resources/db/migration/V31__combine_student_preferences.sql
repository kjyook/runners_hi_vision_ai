-- Each settings endpoint replaces only its own value on the student's preference row.
CREATE TABLE rhv_nav_preferences (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    availability JSON NULL,
    self_reports JSON NULL,
    careers JSON NULL,
    PRIMARY KEY (facility_id, student_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_preferences_availability CHECK (availability IS NULL OR JSON_TYPE(availability)='ARRAY'),
    CONSTRAINT chk_nav_preferences_self_reports CHECK (self_reports IS NULL OR JSON_TYPE(self_reports)='ARRAY'),
    CONSTRAINT chk_nav_preferences_careers CHECK (careers IS NULL OR JSON_TYPE(careers)='ARRAY')
);

INSERT INTO rhv_nav_preferences (facility_id, student_id, availability)
SELECT facility_id, student_id, JSON_ARRAYAGG(JSON_OBJECT('id', availability_id, 'weekday', weekday,
    'start', CAST(start_time AS CHAR), 'end', CAST(end_time AS CHAR)))
FROM rhv_nav_availability GROUP BY facility_id, student_id;

INSERT INTO rhv_nav_preferences (facility_id, student_id, self_reports)
SELECT facility_id, student_id, JSON_ARRAYAGG(JSON_OBJECT('subjectCode', subject_code, 'catalogVersion', catalog_version,
    'interest', interest_rating, 'achievementScale', achievement_scale, 'achievementValue', achievement_value,
    'completed', IF(completed, CAST('true' AS JSON), CAST('false' AS JSON)),
    'updatedAtMs', CAST(UNIX_TIMESTAMP(updated_at)*1000 AS SIGNED)))
FROM rhv_nav_subject_self_report GROUP BY facility_id, student_id
ON DUPLICATE KEY UPDATE self_reports=VALUES(self_reports);

INSERT INTO rhv_nav_preferences (facility_id, student_id, careers)
SELECT facility_id, student_id, JSON_ARRAYAGG(JSON_OBJECT('priority', priority, 'code', career_code,
    'catalogVersion', catalog_version, 'updatedAtMs', CAST(UNIX_TIMESTAMP(updated_at)*1000 AS SIGNED)))
FROM rhv_nav_career_choice GROUP BY facility_id, student_id
ON DUPLICATE KEY UPDATE careers=VALUES(careers);

DROP TABLE rhv_nav_availability;
DROP TABLE rhv_nav_subject_self_report;
DROP TABLE rhv_nav_career_choice;
