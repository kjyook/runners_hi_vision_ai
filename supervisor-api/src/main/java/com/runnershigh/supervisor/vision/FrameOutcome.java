package com.runnershigh.supervisor.vision;

/** 프레임 처리 결과(vision_frames.outcome). 수신 직후는 PENDING 이고 판정 작업이 끝나면 바뀐다. */
public enum FrameOutcome {
    PENDING,
    APPLIED,
    IGNORED_OUT_OF_ORDER,
    IGNORED_SESSION_PAUSED,
    IGNORED_SESSION_ENDED,
    REJECTED_SESSION_MISMATCH,
    /** 처리 중 오류(로그 확인). 같은 학생의 다음 프레임 처리는 계속한다. */
    FAILED
}
