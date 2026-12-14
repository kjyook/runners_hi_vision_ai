-- SPEC-018-WI-07 / SPEC-017 WI-09·10: 학습 성향 진단 결과, 과목 흥미·성취 자기보고, 희망 진로, 선택과목 추천 이력.
-- 새 테이블만 만들고 팀 테이블은 바꾸지 않는다. 이름·용도는 2026-11-23 사용자 승인("이대로 진행") 후 팀에 공유한다.
-- 문항·채점표·과목 카탈로그·진로 연계표는 테이블이 아니라 버전이 붙은 자료 파일(resources/student-nav/*.json)이다.

-- 진단 응답과 채점 결과. 문항 버전을 함께 저장해 문항이 바뀌어도 지난 결과를 그대로 읽는다.
CREATE TABLE rhv_nav_assessment_result (
    result_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assessment_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    answers_json JSON NOT NULL,
    scores_json JSON NOT NULL,
    submitted_at TIMESTAMP(3) NOT NULL,
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    INDEX ix_nav_assessment_student_time (facility_id, student_id, submitted_at)
);

-- 과목별 흥미(1~5)·성취·이수 여부 자기보고. 웹캠으로 흥미를 판단하지 않는다.
CREATE TABLE rhv_nav_subject_self_report (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    catalog_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    interest_rating INT NULL,
    achievement_scale VARCHAR(16) NULL,
    achievement_value VARCHAR(8) NULL,
    completed BOOLEAN NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (facility_id, student_id, subject_code),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_self_interest CHECK (interest_rating IS NULL OR interest_rating BETWEEN 1 AND 5),
    CONSTRAINT chk_nav_self_scale CHECK (achievement_scale IS NULL OR achievement_scale IN ('SCORE_100', 'LEVEL_AE')),
    CONSTRAINT chk_nav_self_pair CHECK ((achievement_scale IS NULL) = (achievement_value IS NULL))
);

-- 희망 진로(우선순위 1~3)
CREATE TABLE rhv_nav_career_choice (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    priority INT NOT NULL,
    career_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    catalog_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (facility_id, student_id, priority),
    UNIQUE KEY uq_nav_career_choice (facility_id, student_id, career_code),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_career_priority CHECK (priority BETWEEN 1 AND 3)
);

-- 선택과목 추천 이력: 입력 스냅샷·가중치·알고리즘·카탈로그 버전과 결과를 그대로 남긴다.
CREATE TABLE rhv_nav_subject_recommendation (
    recommendation_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generated_at TIMESTAMP(3) NOT NULL,
    algorithm_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    catalog_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    weights_json JSON NOT NULL,
    input_json JSON NOT NULL,
    result_json JSON NOT NULL,
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    INDEX ix_nav_recommendation_student_time (facility_id, student_id, generated_at)
);
