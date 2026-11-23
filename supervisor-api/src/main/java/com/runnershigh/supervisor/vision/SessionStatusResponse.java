package com.runnershigh.supervisor.vision;

import java.time.Instant;

/**
 * 세션 상태 조회·변경 응답.
 *
 * @param change 변경 요청 처리 결과. 조회(GET)에서는 null
 *               (APPLIED: 바뀜 · UNCHANGED: 이미 그 상태라 그대로 · IN_PROGRESS: 대기 시간을 넘겨 계속 처리 중)
 */
public record SessionStatusResponse(String sessionId, SessionState state, Instant stateChangedAt, Change change) {

    public enum Change { APPLIED, UNCHANGED, IN_PROGRESS }

    public static SessionStatusResponse of(MonitoringSession s, Change change) {
        return new SessionStatusResponse(s.getSessionId(), s.getState(), s.getStateChangedAt(), change);
    }
}
