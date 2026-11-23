-- SPEC-015 v2(2026-11-10 사용자 승인): AI 모델의 카테고리 값에 unknown(판단 보류)과 신뢰값(0~1)을 받는다.
-- 1) 카테고리 5개를 BOOLEAN → 'YES' | 'NO' | 'UNKNOWN' 문자열로 바꾼다. 기존 행은 1→YES, 0→NO 로 옮긴다.
--    NULL 은 지금처럼 "값 없음"(분석 불가 프레임)이다.
ALTER TABLE vision_frames
    MODIFY presence     VARCHAR(10) NULL,
    MODIFY lying_down   VARCHAR(10) NULL,
    MODIFY phone_usage  VARCHAR(10) NULL,
    MODIFY head_down    VARCHAR(10) NULL,
    MODIFY hand_visible VARCHAR(10) NULL;

UPDATE vision_frames SET
    presence     = CASE presence     WHEN '1' THEN 'YES' WHEN '0' THEN 'NO' ELSE presence END,
    lying_down   = CASE lying_down   WHEN '1' THEN 'YES' WHEN '0' THEN 'NO' ELSE lying_down END,
    phone_usage  = CASE phone_usage  WHEN '1' THEN 'YES' WHEN '0' THEN 'NO' ELSE phone_usage END,
    head_down    = CASE head_down    WHEN '1' THEN 'YES' WHEN '0' THEN 'NO' ELSE head_down END,
    hand_visible = CASE hand_visible WHEN '1' THEN 'YES' WHEN '0' THEN 'NO' ELSE hand_visible END;

-- 2) 카테고리별 신뢰값(0~1). 저장·표시만 하고 판정에는 쓰지 않는다. 보내지 않으면 NULL.
ALTER TABLE vision_frames
    ADD COLUMN presence_confidence     DOUBLE NULL AFTER hand_visible,
    ADD COLUMN lying_down_confidence   DOUBLE NULL AFTER presence_confidence,
    ADD COLUMN phone_usage_confidence  DOUBLE NULL AFTER lying_down_confidence,
    ADD COLUMN head_down_confidence    DOUBLE NULL AFTER phone_usage_confidence,
    ADD COLUMN hand_visible_confidence DOUBLE NULL AFTER head_down_confidence;

-- 3) 행동별 마지막 판단 시각. 판단 보류(UNKNOWN)가 이어진 구간을 끊는 데 쓴다. 기존 행은 마지막 감지 시각으로 채운다.
ALTER TABLE behavior_episodes
    ADD COLUMN last_observed_at DATETIME(3) NULL AFTER last_seen_at;

UPDATE behavior_episodes SET last_observed_at = last_seen_at WHERE last_observed_at IS NULL;
