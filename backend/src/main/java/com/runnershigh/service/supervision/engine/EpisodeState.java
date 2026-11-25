package com.runnershigh.service.supervision.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 진행 중인 행동 구간. 지속 시간은 startedAt ~ lastSeenAt(캡처 시각) 이다.
 * 미검출 프레임(missStreak)은 지속 시간을 늘리지 않는다. 다시 감지되면 처음 시작 시각부터 이어서 계산한다.
 * lastObservedAt 은 이 행동을 마지막으로 판단(감지 또는 미검출)한 캡처 시각이다. 판단 보류(UNKNOWN) 프레임은 바꾸지 않는다.
 */
public record EpisodeState(
        Behavior behavior,
        Instant startedAt,
        String startFrameId,
        String startEvidenceRef,
        Instant lastSeenAt,
        int missStreak,
        Instant confirmedAt,
        String confirmFrameId,
        String confirmEvidenceRef,
        Instant lastObservedAt) {

    public EpisodeState {
        Objects.requireNonNull(behavior, "behavior");
        Objects.requireNonNull(startedAt, "startedAt");
        Objects.requireNonNull(lastSeenAt, "lastSeenAt");
        if (lastObservedAt == null) {
            lastObservedAt = lastSeenAt;
        }
    }

    /** lastObservedAt 을 따로 기록하지 않은 구간(마지막 감지 시각으로 본다) */
    public EpisodeState(Behavior behavior, Instant startedAt, String startFrameId, String startEvidenceRef,
                        Instant lastSeenAt, int missStreak, Instant confirmedAt, String confirmFrameId,
                        String confirmEvidenceRef) {
        this(behavior, startedAt, startFrameId, startEvidenceRef, lastSeenAt, missStreak, confirmedAt, confirmFrameId,
                confirmEvidenceRef, lastSeenAt);
    }

    public static EpisodeState start(Behavior behavior, FrameInput frame) {
        return new EpisodeState(behavior, frame.capturedAt(), frame.frameId(), frame.evidenceRef(),
                frame.capturedAt(), 0, null, null, null, frame.capturedAt());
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
        return new EpisodeState(behavior, startedAt, startFrameId, startEvidenceRef, frame.capturedAt(), 0,
                confirmedAt, confirmFrameId, confirmEvidenceRef, frame.capturedAt());
    }

    EpisodeState missed(Instant observedAt) {
        return new EpisodeState(behavior, startedAt, startFrameId, startEvidenceRef, lastSeenAt, missStreak + 1,
                confirmedAt, confirmFrameId, confirmEvidenceRef, observedAt);
    }

    EpisodeState confirm(FrameInput frame) {
        return new EpisodeState(behavior, startedAt, startFrameId, startEvidenceRef, lastSeenAt, missStreak,
                frame.capturedAt(), frame.frameId(), frame.evidenceRef(), lastObservedAt);
    }
}
