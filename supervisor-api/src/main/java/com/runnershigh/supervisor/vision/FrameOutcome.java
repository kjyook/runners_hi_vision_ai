package com.runnershigh.supervisor.vision;

/**
 * 프레임 처리 결과(vision_frames.outcome). 수신 직후는 PENDING 이고 판정 작업이 끝나면 바뀐다.
 * <p>FAILED_* 프레임은 판정에 반영하지 않는다(관찰 누락과 같게 취급). 이후 판정에 미치는 영향은
 * {@link com.runnershigh.supervisor.monitoring.FrameDispatcher} 설명과 docs/service/supervisor-monitoring.md 를 따른다.</p>
 */
public enum FrameOutcome {
    PENDING,
    APPLIED,
    IGNORED_OUT_OF_ORDER,
    IGNORED_SESSION_PAUSED,
    IGNORED_SESSION_ENDED,
    REJECTED_SESSION_MISMATCH,
    /** 데이터 형식 오류(필수 카테고리 누락, 없는 학생 등). 다시 시도해도 같으므로 재시도하지 않는다. */
    FAILED_INVALID_DATA,
    /** 일시적 서버 오류(DB 연결·잠금·타임아웃)가 재시도 한도를 넘었다. */
    FAILED_RETRY_EXHAUSTED,
    /** 분류되지 않은 처리 오류(프로그램 오류 가능성, 로그 확인). 재시도하지 않는다. */
    FAILED
}
