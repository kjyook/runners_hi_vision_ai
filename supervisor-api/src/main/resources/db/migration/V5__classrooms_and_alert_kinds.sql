-- SPEC-015 v1(2026-11-22 사용자 승인): 반(교실) 단위 화면과 알림 확장.
-- 1) 반과 학생 배정. 기존 학생 테이블은 바꾸지 않고(ALTER 없음) 새 테이블로 연결한다. 학생 1명 = 반 1개.
CREATE TABLE classrooms (
    id             BIGINT      NOT NULL AUTO_INCREMENT,
    institution_id BIGINT      NOT NULL,
    name           VARCHAR(50) NOT NULL,
    display_order  INT         NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_classrooms_institution (institution_id, display_order)
);

CREATE TABLE classroom_students (
    student_id   BIGINT NOT NULL,
    classroom_id BIGINT NOT NULL,
    PRIMARY KEY (student_id),
    KEY idx_classroom_students_classroom (classroom_id),
    CONSTRAINT fk_classroom_students_classroom FOREIGN KEY (classroom_id) REFERENCES classrooms (id)
);

-- 2) 알림 종류: 비몰입(NON_FOCUSED) 외에 카메라·연결 문제(CHECK_NEEDED) 알림도 이벤트 행으로 남긴다(사유 없음).
--    같은 학생·종류의 알림이 10분 안에 다시 생기면 이벤트는 남기되 알림으로 띄우지 않는다(notified=false).
ALTER TABLE non_focus_events
    ADD COLUMN kind     VARCHAR(20) NOT NULL DEFAULT 'NON_FOCUSED' AFTER session_id,
    ADD COLUMN notified BOOLEAN     NOT NULL DEFAULT TRUE AFTER kind,
    MODIFY reason VARCHAR(20) NULL,
    ADD KEY idx_events_alert_list (institution_id, notified, confirmed_at),
    ADD KEY idx_events_student_kind (student_id, kind, confirmed_at);
