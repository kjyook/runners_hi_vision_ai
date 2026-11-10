package com.runnershigh.supervisor.monitoring.engine;

import java.time.Instant;

/**
 * 화면 설명용 행동 진행 상황. 프론트는 이 값을 그대로 그리고 규칙을 다시 계산하지 않는다.
 */
public record BehaviorProgress(
        Behavior behavior,
        Instant startedAt,
        Instant lastSeenAt,
        long durationSeconds,
        Long suspectAfterSeconds,
        Long nonFocusAfterSeconds,
        MonitoringStatus level,
        boolean inGrace) {
}
