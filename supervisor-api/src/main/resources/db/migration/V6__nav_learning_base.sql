-- SPEC-017 WI-03: 학생 학습 내비게이션 기본 테이블.
-- 공용 DB 규칙에 맞춰 CREATE TABLE 만 사용한다(기존 테이블 ALTER·DROP 없음). 이름은 nav_ 접두사.
-- 학생·기관은 기존 students.id / institutions.id 를 쓰지만 공용 DB 의 구조가 확정되지 않아 외부 FK 는 걸지 않는다(앱에서 검사).

CREATE TABLE nav_subjects (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    institution_id  BIGINT       NULL,            -- NULL = 모든 기관 공통 과목
    name            VARCHAR(50)  NOT NULL,
    display_order   INT          NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_nav_subjects_name (institution_id, name)
);

CREATE TABLE nav_study_plans (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    student_id       BIGINT       NOT NULL,
    subject_id       BIGINT       NULL,
    title            VARCHAR(100) NOT NULL,
    plan_date        DATE         NOT NULL,       -- 서울 기준 학습일
    target_amount    INT          NULL,
    unit             VARCHAR(20)  NULL,           -- PROBLEM | PAGE | WORD | PASSAGE | CHAPTER | LECTURE | MINUTE | ITEM
    difficulty       INT          NULL,           -- 1(쉬움) ~ 3(어려움)
    expected_minutes INT          NULL,
    status           VARCHAR(20)  NOT NULL,       -- PLANNED | IN_PROGRESS | DONE | SKIPPED
    created_at       DATETIME(3)  NOT NULL,
    updated_at       DATETIME(3)  NOT NULL,
    completed_at     DATETIME(3)  NULL,
    deleted_at       DATETIME(3)  NULL,
    PRIMARY KEY (id),
    KEY idx_nav_plans_student_date (student_id, plan_date),
    CONSTRAINT fk_nav_plans_subject FOREIGN KEY (subject_id) REFERENCES nav_subjects (id)
);

CREATE TABLE nav_progress_events (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    plan_id          BIGINT       NOT NULL,
    student_id       BIGINT       NOT NULL,
    completed_amount INT          NOT NULL,       -- 누적 완료 수량
    recorded_at      DATETIME(3)  NOT NULL,
    request_id       VARCHAR(64)  NULL,           -- Idempotency-Key(같은 요청 반복 시 1건)
    PRIMARY KEY (id),
    UNIQUE KEY uk_nav_progress_request (request_id),
    KEY idx_nav_progress_plan_time (plan_id, recorded_at),
    CONSTRAINT fk_nav_progress_plan FOREIGN KEY (plan_id) REFERENCES nav_study_plans (id)
);

CREATE TABLE nav_study_sessions (
    id                    BIGINT       NOT NULL AUTO_INCREMENT,
    student_id            BIGINT       NOT NULL,
    plan_id               BIGINT       NULL,
    subject_id            BIGINT       NULL,
    session_type          VARCHAR(20)  NOT NULL,  -- SELF_STUDY | CLASS
    monitoring_session_id VARCHAR(100) NULL,      -- 기존 monitoring_sessions.session_id(카메라 세션)
    started_at            DATETIME(3)  NOT NULL,
    ended_at              DATETIME(3)  NULL,
    end_reason            VARCHAR(20)  NULL,      -- USER | REPLACED
    request_id            VARCHAR(64)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_nav_sessions_monitoring (monitoring_session_id),
    UNIQUE KEY uk_nav_sessions_request (request_id),
    KEY idx_nav_sessions_student_time (student_id, started_at),
    CONSTRAINT fk_nav_sessions_plan FOREIGN KEY (plan_id) REFERENCES nav_study_plans (id),
    CONSTRAINT fk_nav_sessions_subject FOREIGN KEY (subject_id) REFERENCES nav_subjects (id)
);

CREATE TABLE nav_study_breaks (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    session_id  BIGINT       NOT NULL,
    started_at  DATETIME(3)  NOT NULL,
    ended_at    DATETIME(3)  NULL,
    source      VARCHAR(20)  NOT NULL,            -- MANUAL | SUGGESTED
    PRIMARY KEY (id),
    KEY idx_nav_breaks_session_time (session_id, started_at),
    CONSTRAINT fk_nav_breaks_session FOREIGN KEY (session_id) REFERENCES nav_study_sessions (id)
);

CREATE TABLE nav_daily_reflections (
    student_id    BIGINT        NOT NULL,
    study_date    DATE          NOT NULL,
    satisfaction  INT           NULL,             -- 1 ~ 5
    memo          VARCHAR(1000) NULL,
    updated_at    DATETIME(3)   NOT NULL,
    PRIMARY KEY (student_id, study_date)
);
