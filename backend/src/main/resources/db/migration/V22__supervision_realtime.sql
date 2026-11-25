-- SPEC-018-WI-03 / ADR-0011: 감독관 실시간 상태·알림과 반. 새 테이블만 만들고 팀 테이블은 바꾸지 않는다.
-- 이름·용도는 2026-11-23 사용자 승인("이대로 진행") 후 팀에 공유한다.

CREATE TABLE rhv_supervision_classroom (
    classroom_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    display_name VARCHAR(100) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP(3) NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    UNIQUE KEY uq_supervision_classroom_facility (classroom_id, facility_id),
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id),
    CONSTRAINT chk_supervision_classroom_status CHECK (status IN ('active', 'archived')),
    INDEX ix_supervision_classroom_facility (facility_id, status)
);

-- 학생은 한 학습관에서 한 반에만 속한다.
CREATE TABLE rhv_supervision_classroom_student (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    classroom_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assigned_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (facility_id, student_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    FOREIGN KEY (classroom_id, facility_id) REFERENCES rhv_supervision_classroom(classroom_id, facility_id),
    INDEX ix_supervision_classroom_student_room (classroom_id)
);

CREATE TABLE rhv_supervision_classroom_teacher (
    classroom_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    teacher_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assigned_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (classroom_id, teacher_account_id),
    FOREIGN KEY (classroom_id, facility_id) REFERENCES rhv_supervision_classroom(classroom_id, facility_id),
    FOREIGN KEY (teacher_account_id) REFERENCES rhv_account(account_id),
    INDEX ix_supervision_classroom_teacher_account (teacher_account_id, facility_id)
);

-- 학생별 최신 실시간 상태. snapshot_json 은 판정 엔진 상태(진행 중 행동 구간 포함)다.
CREATE TABLE rhv_supervision_live_state (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(16) NULL,
    last_report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    last_captured_at TIMESTAMP(3) NULL,
    last_received_at TIMESTAMP(3) NULL,
    person_visible VARCHAR(8) NULL,
    phone_interaction VARCHAR(8) NULL,
    head_down VARCHAR(8) NULL,
    reading_or_writing VARCHAR(8) NULL,
    desk_resting VARCHAR(8) NULL,
    frame_state VARCHAR(16) NULL,
    open_alert_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    snapshot_json JSON NOT NULL,
    revision BIGINT NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (facility_id, student_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_supervision_live_status CHECK (status IN ('FOCUSED', 'SUSPECTED', 'NON_FOCUSED', 'CHECK_REQUIRED')),
    INDEX ix_supervision_live_received (last_received_at)
);

-- 1분 최신 상태 보고 기록(사진 없음). 오늘 실시간 통계·타임라인용이며 보고·통계 원본은 팀 15분 구간이다.
CREATE TABLE rhv_supervision_status_sample (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    captured_at TIMESTAMP(3) NOT NULL,
    received_at TIMESTAMP(3) NOT NULL,
    analysis_status VARCHAR(16) NOT NULL,
    person_visible VARCHAR(8) NULL,
    phone_interaction VARCHAR(8) NULL,
    head_down VARCHAR(8) NULL,
    reading_or_writing VARCHAR(8) NULL,
    desk_resting VARCHAR(8) NULL,
    frame_state VARCHAR(16) NOT NULL,
    evidence_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    outcome VARCHAR(24) NOT NULL,
    PRIMARY KEY (facility_id, student_id, report_id),
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_supervision_sample_analysis CHECK (analysis_status IN ('ok', 'unavailable')),
    CONSTRAINT chk_supervision_sample_outcome CHECK (outcome IN ('applied', 'ignored_out_of_order', 'ignored_paused')),
    INDEX ix_supervision_sample_time (facility_id, student_id, captured_at),
    INDEX ix_supervision_sample_received (received_at)
);

-- 실시간 알림. 근거는 학생 단말 사진의 참조 ID 와 시각만 보관한다(ADR-0009).
CREATE TABLE rhv_supervision_alert (
    alert_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    kind VARCHAR(16) NOT NULL,
    behavior VARCHAR(16) NULL,
    started_at TIMESTAMP(3) NOT NULL,
    confirmed_at TIMESTAMP(3) NOT NULL,
    ended_at TIMESTAMP(3) NULL,
    end_status VARCHAR(24) NULL,
    notified BOOLEAN NOT NULL,
    evidence_json JSON NOT NULL,
    acknowledged_by VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    acknowledged_at TIMESTAMP(3) NULL,
    created_at TIMESTAMP(3) NOT NULL,
    FOREIGN KEY (student_id, facility_id) REFERENCES rhv_student(student_id, facility_id),
    CONSTRAINT chk_supervision_alert_kind CHECK (kind IN ('NON_FOCUS', 'CHECK_NEEDED')),
    INDEX ix_supervision_alert_list (facility_id, notified, confirmed_at),
    INDEX ix_supervision_alert_cooldown (facility_id, student_id, kind, confirmed_at)
);
