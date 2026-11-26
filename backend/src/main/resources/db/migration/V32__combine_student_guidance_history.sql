-- Assessments and recommendations have independent identity spaces and immutable results.
CREATE TABLE rhv_nav_guidance_history (
    kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    history_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recorded_at TIMESTAMP(3) NOT NULL,
    rules_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    catalog_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    weights_json JSON NULL,
    input_json JSON NOT NULL,
    result_json JSON NOT NULL,
    PRIMARY KEY (kind, history_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    INDEX ix_nav_guidance_history_student (facility_id, student_id, kind, recorded_at, history_id),
    CONSTRAINT chk_nav_guidance_history_kind CHECK (
        (kind='ASSESSMENT' AND catalog_version IS NULL AND weights_json IS NULL)
        OR (kind='RECOMMENDATION' AND catalog_version IS NOT NULL AND weights_json IS NOT NULL))
);

INSERT INTO rhv_nav_guidance_history (kind, history_id, facility_id, student_id, recorded_at, rules_version, input_json, result_json)
SELECT 'ASSESSMENT', result_id, facility_id, student_id, submitted_at, assessment_version, answers_json, scores_json
FROM rhv_nav_assessment_result;

INSERT INTO rhv_nav_guidance_history (kind, history_id, facility_id, student_id, recorded_at, rules_version,
    catalog_version, weights_json, input_json, result_json)
SELECT 'RECOMMENDATION', recommendation_id, facility_id, student_id, generated_at, algorithm_version,
    catalog_version, weights_json, input_json, result_json
FROM rhv_nav_subject_recommendation;

DROP TABLE rhv_nav_assessment_result;
DROP TABLE rhv_nav_subject_recommendation;
