-- SPEC-018-WI-04 / ADR-0011: 학생 학습 내비게이션. 새 테이블만 만들고 팀 테이블은 바꾸지 않는다.
-- 이름·용도는 2026-11-23 사용자 승인("이대로 진행") 후 팀에 공유한다. 학습 세션·휴식은 팀 세션·일시정지를 쓴다.

-- 과목. facility_id NULL = 모든 학습관 공통
CREATE TABLE rhv_nav_subject (
    subject_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    display_name VARCHAR(50) NOT NULL,
    display_order INT NOT NULL,
    created_at TIMESTAMP(3) NOT NULL,
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id),
    INDEX ix_nav_subject_facility (facility_id, display_order)
);

CREATE TABLE rhv_nav_study_plan (
    plan_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    title VARCHAR(100) NOT NULL,
    plan_date DATE NOT NULL,
    target_amount INT NULL,
    unit VARCHAR(16) NULL,
    difficulty INT NULL,
    expected_minutes INT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP(3) NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    completed_at TIMESTAMP(3) NULL,
    deleted_at TIMESTAMP(3) NULL,
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (subject_id) REFERENCES rhv_nav_subject(subject_id),
    CONSTRAINT chk_nav_plan_status CHECK (status IN ('PLANNED', 'IN_PROGRESS', 'DONE', 'SKIPPED')),
    CONSTRAINT chk_nav_plan_unit CHECK (unit IS NULL OR unit IN ('PROBLEM', 'PAGE', 'WORD', 'PASSAGE', 'CHAPTER', 'LECTURE', 'MINUTE', 'ITEM')),
    CONSTRAINT chk_nav_plan_numbers CHECK ((target_amount IS NULL OR target_amount BETWEEN 1 AND 100000)
        AND (difficulty IS NULL OR difficulty BETWEEN 1 AND 3) AND (expected_minutes IS NULL OR expected_minutes BETWEEN 1 AND 1440)),
    INDEX ix_nav_plan_student_date (facility_id, student_id, plan_date)
);

-- 진도(누적 완료 수량). request_id 는 같은 요청 반복을 한 번만 저장하는 키
CREATE TABLE rhv_nav_progress_event (
    event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    plan_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    completed_amount INT NOT NULL,
    recorded_at TIMESTAMP(3) NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    UNIQUE KEY uq_nav_progress_request (facility_id, student_id, request_id),
    FOREIGN KEY (plan_id) REFERENCES rhv_nav_study_plan(plan_id),
    CONSTRAINT chk_nav_progress_amount CHECK (completed_amount BETWEEN 0 AND 100000),
    INDEX ix_nav_progress_plan_time (plan_id, recorded_at)
);

-- 팀 학습 세션(rhv_study_state·rhv_session_event_*) ↔ 계획·과목·자습/수업. 세션 시간·휴식은 팀 기록에서 읽는다.
CREATE TABLE rhv_nav_session_link (
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    subject_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    session_type VARCHAR(16) NOT NULL,
    linked_at TIMESTAMP(3) NOT NULL,
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (plan_id) REFERENCES rhv_nav_study_plan(plan_id),
    FOREIGN KEY (subject_id) REFERENCES rhv_nav_subject(subject_id),
    CONSTRAINT chk_nav_session_type CHECK (session_type IN ('SELF_STUDY', 'CLASS')),
    INDEX ix_nav_session_link_student (facility_id, student_id, linked_at)
);

CREATE TABLE rhv_nav_daily_reflection (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    study_date DATE NOT NULL,
    satisfaction INT NULL,
    memo VARCHAR(1000) NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (facility_id, student_id, study_date),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_reflection_satisfaction CHECK (satisfaction IS NULL OR satisfaction BETWEEN 1 AND 5)
);

-- 공부 가능 시간(요일 1=월 ~ 7=일, 서울 시각)
CREATE TABLE rhv_nav_availability (
    availability_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    weekday INT NOT NULL,
    start_time TIME NOT NULL,
    end_time TIME NOT NULL,
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_availability CHECK (weekday BETWEEN 1 AND 7 AND start_time < end_time),
    INDEX ix_nav_availability_student (facility_id, student_id, weekday)
);

CREATE TABLE rhv_nav_routine (
    routine_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    routine_date DATE NOT NULL,
    generated_by VARCHAR(16) NOT NULL,
    algorithm_version VARCHAR(32) NOT NULL,
    created_at TIMESTAMP(3) NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    UNIQUE KEY uq_nav_routine_day (facility_id, student_id, routine_date),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_routine_generated CHECK (generated_by IN ('RULE', 'EDITED'))
);

CREATE TABLE rhv_nav_routine_block (
    block_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    routine_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    subject_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    starts_at TIMESTAMP(3) NOT NULL,
    ends_at TIMESTAMP(3) NOT NULL,
    block_type VARCHAR(16) NOT NULL,
    label VARCHAR(100) NULL,
    status VARCHAR(16) NOT NULL,
    FOREIGN KEY (routine_id) REFERENCES rhv_nav_routine(routine_id),
    CONSTRAINT chk_nav_block_type CHECK (block_type IN ('STUDY', 'BREAK', 'REVIEW')),
    CONSTRAINT chk_nav_block_status CHECK (status IN ('PLANNED', 'DONE', 'SKIPPED')),
    CONSTRAINT chk_nav_block_time CHECK (starts_at < ends_at),
    INDEX ix_nav_block_routine (routine_id, starts_at)
);

-- 휴식 제안과 학생 결정. 받아들인 휴식 자체는 팀 일시정지로 기록된다.
CREATE TABLE rhv_nav_break_suggestion (
    suggestion_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    suggested_at TIMESTAMP(3) NOT NULL,
    trigger_type VARCHAR(8) NOT NULL,
    decision VARCHAR(8) NOT NULL,
    decided_at TIMESTAMP(3) NOT NULL,
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_suggestion CHECK (trigger_type IN ('TIME', 'DROP') AND decision IN ('ACCEPTED', 'SKIPPED')),
    INDEX ix_nav_suggestion_session (session_id, decided_at)
);

-- 학생별 하루 요약(90일 보관, SPEC-018 Q-06). 원본은 팀 15분 구간(관찰 상세 30일)이다.
CREATE TABLE rhv_nav_focus_hourly (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    study_date DATE NOT NULL,
    hour INT NOT NULL,
    focused_frames INT NOT NULL,
    lying_frames INT NOT NULL,
    phone_frames INT NOT NULL,
    absence_frames INT NOT NULL,
    undetermined_frames INT NOT NULL,
    focused_seconds INT NOT NULL,
    observed_seconds INT NOT NULL,
    study_seconds INT NOT NULL,
    net_seconds INT NOT NULL,
    camera_net_seconds INT NOT NULL,
    computed_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (facility_id, student_id, study_date, hour),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_nav_hourly_hour CHECK (hour BETWEEN 0 AND 23)
);

CREATE TABLE rhv_nav_focus_day (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    study_date DATE NOT NULL,
    longest_streak_seconds INT NOT NULL,
    absence_count INT NOT NULL,
    cadence_ms INT NOT NULL,
    computed_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (facility_id, student_id, study_date),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id)
);
