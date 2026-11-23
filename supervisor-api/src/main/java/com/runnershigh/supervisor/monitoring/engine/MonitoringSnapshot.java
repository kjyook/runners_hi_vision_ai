package com.runnershigh.supervisor.monitoring.engine;

import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * 학생 한 명(한 세션)의 판정 상태. 엔진은 이 값을 받아 새 값을 돌려주는 순수 함수다.
 * 서비스 계층이 DB(student_monitoring_states + behavior_episodes)와 상호 변환한다.
 */
public record MonitoringSnapshot(
        MonitoringStatus status,
        Behavior reason,
        Instant statusChangedAt,
        Instant lastCapturedAt,
        Instant lastValidCapturedAt,
        Instant lastReceivedAt,
        Map<Behavior, EpisodeState> episodes) {

    public MonitoringSnapshot {
        Objects.requireNonNull(status, "status");
        EnumMap<Behavior, EpisodeState> copy = new EnumMap<>(Behavior.class);
        if (episodes != null) {
            copy.putAll(episodes);
        }
        episodes = Collections.unmodifiableMap(copy);
    }

    public static MonitoringSnapshot initial() {
        return new MonitoringSnapshot(MonitoringStatus.FOCUSED, null, null, null, null, null, Map.of());
    }

    public EpisodeState episode(Behavior behavior) {
        return episodes.get(behavior);
    }
}
