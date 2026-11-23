-- SPEC-017 WI-06·08: 루틴·가능 시간·휴식 제안 기록·일 집계 캐시. CREATE TABLE 만 사용(ALTER·DROP 없음).

CREATE TABLE nav_availabilities (
    id          BIGINT  NOT NULL AUTO_INCREMENT,
    student_id  BIGINT  NOT NULL,
    weekday     INT     NOT NULL,                 -- 1(월) ~ 7(일)
    start_time  TIME    NOT NULL,
    end_time    TIME    NOT NULL,
    PRIMARY KEY (id),
    KEY idx_nav_avail_student (student_id, weekday)
);

CREATE TABLE nav_routines (
    id                 BIGINT       NOT NULL AUTO_INCREMENT,
    student_id         BIGINT       NOT NULL,
    routine_date       DATE         NOT NULL,
    generated_by       VARCHAR(20)  NOT NULL,     -- RULE | EDITED
    algorithm_version  VARCHAR(20)  NOT NULL,
    created_at         DATETIME(3)  NOT NULL,
    updated_at         DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_nav_routines_day (student_id, routine_date)
);

CREATE TABLE nav_routine_blocks (
    id          BIGINT        NOT NULL AUTO_INCREMENT,
    routine_id  BIGINT        NOT NULL,
    plan_id     BIGINT        NULL,
    subject_id  BIGINT        NULL,
    starts_at   DATETIME(3)   NOT NULL,
    ends_at     DATETIME(3)   NOT NULL,
    block_type  VARCHAR(20)   NOT NULL,           -- STUDY | BREAK | REVIEW
    label       VARCHAR(100)  NULL,
    status      VARCHAR(20)   NOT NULL,           -- PLANNED | DONE | SKIPPED
    PRIMARY KEY (id),
    KEY idx_nav_blocks_routine (routine_id, starts_at),
    CONSTRAINT fk_nav_blocks_routine FOREIGN KEY (routine_id) REFERENCES nav_routines (id)
);

CREATE TABLE nav_break_suggestions (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    session_id    BIGINT       NOT NULL,
    suggested_at  DATETIME(3)  NOT NULL,
    trigger_type  VARCHAR(10)  NOT NULL,          -- TIME | DROP
    decision      VARCHAR(10)  NOT NULL,          -- ACCEPTED | SKIPPED
    decided_at    DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_nav_suggest_session (session_id, decided_at),
    CONSTRAINT fk_nav_suggest_session FOREIGN KEY (session_id) REFERENCES nav_study_sessions (id)
);

-- 지난 날짜의 시간별 집계 캐시(원천 프레임 재조회 방지). 학습일이 끝나고 1시간 지난 뒤 계산한 값만 확정으로 본다.
CREATE TABLE nav_focus_hourly (
    student_id          BIGINT       NOT NULL,
    study_date          DATE         NOT NULL,
    hour                INT          NOT NULL,    -- 0 ~ 23 (서울)
    focused_frames      INT          NOT NULL,
    lying_frames        INT          NOT NULL,
    phone_frames        INT          NOT NULL,
    absence_frames      INT          NOT NULL,
    undetermined_frames INT          NOT NULL,
    focused_seconds     INT          NOT NULL,
    observed_seconds    INT          NOT NULL,
    study_seconds       INT          NOT NULL,
    net_seconds         INT          NOT NULL,
    camera_net_seconds  INT          NOT NULL,
    computed_at         DATETIME(3)  NOT NULL,
    PRIMARY KEY (student_id, study_date, hour)
);

CREATE TABLE nav_focus_days (
    student_id              BIGINT       NOT NULL,
    study_date              DATE         NOT NULL,
    longest_streak_seconds  INT          NOT NULL,
    absence_count           INT          NOT NULL,
    computed_at             DATETIME(3)  NOT NULL,
    PRIMARY KEY (student_id, study_date)
);
