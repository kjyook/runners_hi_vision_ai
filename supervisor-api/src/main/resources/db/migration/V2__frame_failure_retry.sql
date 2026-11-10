-- 프레임 판정 실패 구분과 일시적 오류 재시도.
-- outcome 에 FAILED_INVALID_DATA(데이터 형식 오류) · FAILED_RETRY_EXHAUSTED(일시 오류 재시도 한도 초과)가 추가된다.
-- FAILED 는 분류되지 않은 오류로 의미를 좁힌다(기존 FAILED 행은 그대로 둔다).
ALTER TABLE vision_frames
    ADD COLUMN attempt_count   INT          NOT NULL DEFAULT 0 AFTER processed_at,  -- 판정 시도 횟수
    ADD COLUMN next_attempt_at DATETIME(3)  NULL AFTER attempt_count,               -- 일시 오류 뒤 다시 시도할 시각(PENDING 일 때만)
    ADD COLUMN last_error      VARCHAR(255) NULL AFTER next_attempt_at;             -- "종류:원인 예외 클래스명"(메시지 미저장)
