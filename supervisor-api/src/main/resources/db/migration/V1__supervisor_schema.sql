-- 감독관 모니터링 전용 테이블 (제안). 모든 시각은 UTC DATETIME(3).
-- 기관·학생·감독관 테이블(institutions/students/supervisors)은 실제 공동 DB 의 것을 쓰므로 여기서 만들지 않는다.
--   로컬 개발에서는 db/directory 의 마이그레이션이 같은 이름으로 만든다(local 프로파일 전용).
-- 공동 DB 의 다른 테이블과 섞이지 않도록 외래 키는 이 파일의 테이블끼리만 건다.

-- 임시 인증: 기존 인증 체계 확인 전까지 Bearer 토큰(SHA-256 해시만 저장)
CREATE TABLE api_tokens (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    token_sha256    VARCHAR(64)  NOT NULL,
    principal_type  VARCHAR(20)  NOT NULL,   -- SUPERVISOR | STUDENT | INGEST_SERVICE
    institution_id  BIGINT       NOT NULL,
    student_id      BIGINT       NULL,
    supervisor_id   BIGINT       NULL,
    label           VARCHAR(100) NULL,
    created_at      DATETIME(3)  NOT NULL,
    revoked_at      DATETIME(3)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_api_tokens_hash (token_sha256)
);

CREATE TABLE monitoring_sessions (
    session_id      VARCHAR(100) NOT NULL,
    student_id      BIGINT       NOT NULL,
    state           VARCHAR(20)  NOT NULL,   -- ACTIVE | PAUSED | ENDED
    started_at      DATETIME(3)  NOT NULL,
    state_changed_at DATETIME(3) NOT NULL,
    last_frame_at   DATETIME(3)  NULL,
    PRIMARY KEY (session_id),
    KEY idx_sessions_student_state (student_id, state)
);

-- Vision AI 프레임 결과. 이미지는 기존 시스템에 저장되어 있으므로 참조값만 둔다.
CREATE TABLE vision_frames (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    frame_id        VARCHAR(100) NOT NULL,
    student_id      BIGINT       NOT NULL,
    session_id      VARCHAR(100) NOT NULL,
    captured_at     DATETIME(3)  NOT NULL,
    received_at     DATETIME(3)  NOT NULL,
    frame_status    VARCHAR(20)  NOT NULL,   -- OK | UNAVAILABLE
    presence        BOOLEAN      NULL,
    lying_down      BOOLEAN      NULL,
    phone_usage     BOOLEAN      NULL,
    head_down       BOOLEAN      NULL,
    hand_visible    BOOLEAN      NULL,
    image_ref       VARCHAR(255) NULL,
    outcome         VARCHAR(40)  NOT NULL,   -- PENDING(비동기 대기) | APPLIED | IGNORED_OUT_OF_ORDER | IGNORED_SESSION_PAUSED | IGNORED_SESSION_ENDED | REJECTED_SESSION_MISMATCH | FAILED
    processed_at    DATETIME(3)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_vision_frames_frame_id (frame_id),
    KEY idx_vision_frames_student_session_time (student_id, session_id, captured_at),
    KEY idx_vision_frames_pending (outcome, student_id, captured_at)
);

-- 학생 기기가 올린 캡처 이미지의 메타데이터. 원본 바이트는 ImageStore(로컬 폴더 또는 기존 저장소)에 둔다.
CREATE TABLE vision_images (
    image_ref       VARCHAR(64)  NOT NULL,
    student_id      BIGINT       NOT NULL,
    session_id      VARCHAR(100) NOT NULL,
    frame_id        VARCHAR(100) NOT NULL,
    content_type    VARCHAR(40)  NOT NULL,
    size_bytes      INT          NOT NULL,
    sha256          VARCHAR(64)  NOT NULL,
    captured_at     DATETIME(3)  NOT NULL,
    stored_at       DATETIME(3)  NOT NULL,
    PRIMARY KEY (image_ref),
    UNIQUE KEY uk_vision_images_frame (frame_id),
    KEY idx_vision_images_student_time (student_id, captured_at)
);

CREATE TABLE student_monitoring_states (
    student_id          BIGINT       NOT NULL,
    session_id          VARCHAR(100) NOT NULL,
    status              VARCHAR(20)  NOT NULL,   -- FOCUSED | SUSPECTED | NON_FOCUSED | CHECK_REQUIRED
    reason              VARCHAR(20)  NULL,       -- ABSENCE | LYING_DOWN | PHONE_USAGE | AMBIGUOUS
    state_changed_at    DATETIME(3)  NULL,
    last_frame_at       DATETIME(3)  NULL,
    last_valid_frame_at DATETIME(3)  NULL,
    last_received_at    DATETIME(3)  NULL,
    last_frame_id       VARCHAR(100) NULL,
    open_event_id       BIGINT       NULL,
    updated_at          DATETIME(3)  NOT NULL,
    PRIMARY KEY (student_id),
    KEY idx_states_status_received (status, last_received_at)
);

CREATE TABLE behavior_episodes (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    student_id        BIGINT       NOT NULL,
    session_id        VARCHAR(100) NOT NULL,
    behavior_type     VARCHAR(20)  NOT NULL,
    started_at        DATETIME(3)  NOT NULL,
    start_frame_id    VARCHAR(100) NOT NULL,
    start_image_ref   VARCHAR(255) NULL,
    last_seen_at      DATETIME(3)  NOT NULL,
    miss_streak       INT          NOT NULL,
    confirmed_at      DATETIME(3)  NULL,
    confirm_frame_id  VARCHAR(100) NULL,
    confirm_image_ref VARCHAR(255) NULL,
    ended_at          DATETIME(3)  NULL,
    end_reason        VARCHAR(20)  NULL,          -- NORMAL_RETURN | DATA_GAP | SESSION_RESET
    PRIMARY KEY (id),
    KEY idx_episodes_open (student_id, session_id, ended_at)
);

CREATE TABLE non_focus_events (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    student_id      BIGINT       NOT NULL,
    institution_id  BIGINT       NOT NULL,
    session_id      VARCHAR(100) NOT NULL,
    reason          VARCHAR(20)  NOT NULL,
    started_at      DATETIME(3)  NOT NULL,   -- 대표 행동 최초 감지 시각
    confirmed_at    DATETIME(3)  NOT NULL,   -- 비몰입 확정 시각
    ended_at        DATETIME(3)  NULL,
    end_status      VARCHAR(20)  NULL,       -- 종료 직후 상태 또는 SESSION_RESET
    PRIMARY KEY (id),
    KEY idx_events_student_time (student_id, confirmed_at),
    KEY idx_events_institution (institution_id)
);

CREATE TABLE event_evidence_images (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    event_id        BIGINT       NOT NULL,
    image_ref       VARCHAR(255) NOT NULL,
    frame_id        VARCHAR(100) NULL,
    captured_at     DATETIME(3)  NULL,
    selection_type  VARCHAR(20)  NOT NULL,   -- START | MIDDLE | CONFIRMATION
    PRIMARY KEY (id),
    UNIQUE KEY uk_evidence_event_type (event_id, selection_type),
    CONSTRAINT fk_evidence_event FOREIGN KEY (event_id) REFERENCES non_focus_events (id)
);

CREATE TABLE supervisor_alerts (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    event_id        BIGINT       NOT NULL,
    institution_id  BIGINT       NOT NULL,
    student_id      BIGINT       NOT NULL,
    session_id      VARCHAR(100) NOT NULL,
    reason          VARCHAR(20)  NOT NULL,
    message         VARCHAR(255) NOT NULL,
    created_at      DATETIME(3)  NOT NULL,
    acknowledged_at DATETIME(3)  NULL,
    acknowledged_by BIGINT       NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_alerts_event (event_id),
    KEY idx_alerts_institution_time (institution_id, created_at),
    CONSTRAINT fk_alerts_event FOREIGN KEY (event_id) REFERENCES non_focus_events (id)
);
