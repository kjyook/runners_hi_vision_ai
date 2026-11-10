package com.runnershigh.supervisor.monitoring.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 진행 중인 행동 구간. 지속 시간은 startedAt ~ lastSeenAt(캡처 시각) 이다.
 * 미검출 프레임(missStreak)은 지속 시간을 늘리지 않는다. 다시 감지되면 처음 시작 시각부터 이어서 계산한다.
 */
public record EpisodeState(
        Behavior behavior,
        Instant startedAt,
        String startFrameId,
        String startImageRef,
        Instant lastSeenAt,
        int missStreak,
        Instant confirmedAt,
        String confirmFrameId,
        String confirmImageRef) {

    public EpisodeState {
        Objects.requireNonNull(behavior, "behavior");
        Objects.requireNonNull(startedAt, "startedAt");
        Objects.requireNonNull(lastSeenAt, "lastSeenAt");
    }

    public static EpisodeState start(Behavior behavior, FrameInput frame) {
        return new EpisodeState(behavior, frame.capturedAt(), frame.frameId(), frame.imageRef(),
                frame.capturedAt(), 0, null, null, null);
    }

    public Duration duration() {
        return Duration.between(startedAt, lastSeenAt);
    }

    public boolean confirmed() {
        return confirmedAt != null;
    }

    /** 1장 미검출로 유지 중인 상태 */
    public boolean inGrace() {
        return missStreak > 0;
    }

    EpisodeState seen(FrameInput frame) {
        return new EpisodeState(behavior, startedAt, startFrameId, startImageRef, frame.capturedAt(), 0,
                confirmedAt, confirmFrameId, confirmImageRef);
    }

    EpisodeState missed() {
        return new EpisodeState(behavior, startedAt, startFrameId, startImageRef, lastSeenAt, missStreak + 1,
                confirmedAt, confirmFrameId, confirmImageRef);
    }

    EpisodeState confirm(FrameInput frame) {
        return new EpisodeState(behavior, startedAt, startFrameId, startImageRef, lastSeenAt, missStreak,
                frame.capturedAt(), frame.frameId(), frame.imageRef());
    }
}
