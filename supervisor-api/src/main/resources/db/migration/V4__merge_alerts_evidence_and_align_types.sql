-- SPEC-014 v3(2026-11-10 사용자 승인): 테이블·컬럼 줄이기 + 유형 맞추기.
-- 1) 감독관 알림(supervisor_alerts)과 근거 이미지(event_evidence_images)를 비몰입 이벤트(non_focus_events)에 합친다.
--    알림은 이벤트와 1:1 이고 학생·기관·세션·사유가 중복이었다 → 알림 ID = 이벤트 ID, 확인 시각·확인자만 이벤트에 둔다.
--    알림 문구는 사유로 만들 수 있으므로(AlertMessages) 저장하지 않는다. 발생 시각은 confirmed_at 을 쓴다.
--    근거 이미지는 이벤트당 최대 3장(START·MIDDLE·CONFIRMATION) → 참조값 컬럼 3개. 캡처 시각·frame_id 는 vision_images 에서 읽는다.
ALTER TABLE non_focus_events
    ADD COLUMN start_image_ref   VARCHAR(64) NULL AFTER end_status,
    ADD COLUMN middle_image_ref  VARCHAR(64) NULL AFTER start_image_ref,
    ADD COLUMN confirm_image_ref VARCHAR(64) NULL AFTER middle_image_ref,
    ADD COLUMN acknowledged_at   DATETIME(3) NULL AFTER confirm_image_ref,
    ADD COLUMN acknowledged_by   BIGINT      NULL AFTER acknowledged_at;

UPDATE non_focus_events e
    JOIN supervisor_alerts a ON a.event_id = e.id
SET e.acknowledged_at = a.acknowledged_at,
    e.acknowledged_by = a.acknowledged_by;

-- 근거 이미지 참조값은 서버가 만든 img_<UUID>(36자)만 남는다. 64자를 넘는 예전 클라이언트 지정값은 옮기지 않는다.
UPDATE non_focus_events e
    JOIN event_evidence_images i ON i.event_id = e.id AND i.selection_type = 'START'
SET e.start_image_ref = i.image_ref
WHERE CHAR_LENGTH(i.image_ref) <= 64;
UPDATE non_focus_events e
    JOIN event_evidence_images i ON i.event_id = e.id AND i.selection_type = 'MIDDLE'
SET e.middle_image_ref = i.image_ref
WHERE CHAR_LENGTH(i.image_ref) <= 64;
UPDATE non_focus_events e
    JOIN event_evidence_images i ON i.event_id = e.id AND i.selection_type = 'CONFIRMATION'
SET e.confirm_image_ref = i.image_ref
WHERE CHAR_LENGTH(i.image_ref) <= 64;

DROP TABLE event_evidence_images;
DROP TABLE supervisor_alerts;

-- 알림 목록(기관별·최신순·미확인)을 이벤트에서 바로 조회한다.
ALTER TABLE non_focus_events
    DROP INDEX idx_events_institution,
    ADD KEY idx_events_institution_time (institution_id, confirmed_at),
    ADD KEY idx_events_institution_open (institution_id, acknowledged_at);

-- 2) 유형 맞추기: 이미지 참조값은 vision_images.image_ref(VARCHAR(64))를 기준으로 통일한다(기존 255).
--    64자를 넘는 값은 서버 저장 이미지를 가리킬 수 없으므로(소유 확인 불가) 비운다.
UPDATE vision_frames SET image_ref = NULL WHERE CHAR_LENGTH(image_ref) > 64;
ALTER TABLE vision_frames MODIFY image_ref VARCHAR(64) NULL;
UPDATE behavior_episodes SET start_image_ref = NULL WHERE CHAR_LENGTH(start_image_ref) > 64;
UPDATE behavior_episodes SET confirm_image_ref = NULL WHERE CHAR_LENGTH(confirm_image_ref) > 64;
ALTER TABLE behavior_episodes
    MODIFY start_image_ref   VARCHAR(64) NULL,
    MODIFY confirm_image_ref VARCHAR(64) NULL;

-- 3) 신뢰값은 0~1 만 허용한다(API 검증과 같은 규칙을 DB 에도 둔다).
ALTER TABLE vision_frames
    ADD CONSTRAINT chk_vision_frames_confidence CHECK (
        (presence_confidence     IS NULL OR presence_confidence     BETWEEN 0 AND 1) AND
        (lying_down_confidence   IS NULL OR lying_down_confidence   BETWEEN 0 AND 1) AND
        (phone_usage_confidence  IS NULL OR phone_usage_confidence  BETWEEN 0 AND 1) AND
        (head_down_confidence    IS NULL OR head_down_confidence    BETWEEN 0 AND 1) AND
        (hand_visible_confidence IS NULL OR hand_visible_confidence BETWEEN 0 AND 1));
