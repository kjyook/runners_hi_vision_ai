package com.runnershigh.supervisor.vision;

import java.time.Instant;

/** 판정 대기 프레임 1장: 행 ID 와 재시도 가능 시각(첫 시도 전이면 null) */
public record PendingFrameRef(Long id, Instant nextAttemptAt) {

    public boolean waitingUntil(Instant now) {
        return nextAttemptAt != null && nextAttemptAt.isAfter(now);
    }
}
