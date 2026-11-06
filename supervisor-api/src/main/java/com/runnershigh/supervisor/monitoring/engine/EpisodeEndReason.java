package com.runnershigh.supervisor.monitoring.engine;

public enum EpisodeEndReason {
    /** 연속 미검출로 정상 복귀 */
    NORMAL_RETURN,
    /** 프레임 간격이 maxFrameGap 초과(수신 끊김) */
    DATA_GAP,
    /** 세션 종료·재시작·휴식으로 초기화 */
    SESSION_RESET
}
