package com.runnershigh.supervisor.monitoring.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 비몰입 판정 엔진. Spring·DB 의존이 없는 순수 로직이다.
 *
 * <pre>
 * 프레임 → (역순이면 무시) → (간격 초과면 구간 끊기) → 행동 분류 → 행동별 구간 갱신
 *       → 행동별 수준(FOCUSED/SUSPECTED/NON_FOCUSED) → 가장 강한 수준으로 통합 → 대표 사유
 * </pre>
 *
 * 상태 전이 결과(enteredNonFocus 등)는 {@link EngineResult} 로 돌려주고, 이벤트·알림 생성은 서비스가 한다.
 */
public final class MonitoringEngine {

    private final EngineConfig config;

    public MonitoringEngine(EngineConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    public EngineConfig config() {
        return config;
    }

    /** 프레임 한 장을 반영한다. 같은 프레임의 중복 여부는 호출 전에 frameId 로 거른다. */
    public EngineResult apply(MonitoringSnapshot before, FrameInput frame) {
        Objects.requireNonNull(before, "before");
        Objects.requireNonNull(frame, "frame");

        if (before.lastCapturedAt() != null && !frame.capturedAt().isAfter(before.lastCapturedAt())) {
            return new EngineResult(before, before, Outcome.IGNORED_OUT_OF_ORDER, List.of(), false);
        }

        List<ClosedEpisode> closed = new ArrayList<>();
        EnumMap<Behavior, EpisodeState> episodes = new EnumMap<>(Behavior.class);
        episodes.putAll(before.episodes());

        boolean gapReset = false;
        if (before.lastValidCapturedAt() != null
                && Duration.between(before.lastValidCapturedAt(), frame.capturedAt()).compareTo(config.maxFrameGap()) > 0
                && !episodes.isEmpty()) {
            for (EpisodeState ep : episodes.values()) {
                closed.add(new ClosedEpisode(ep, ep.lastSeenAt(), EpisodeEndReason.DATA_GAP));
            }
            episodes.clear();
            gapReset = true;
        }

        if (!frame.analyzable()) {
            // 카메라/분석 불가: 구간은 멈춰 두고(늘리지도 끝내지도 않음) 확인 필요로 표시한다.
            MonitoringSnapshot after = new MonitoringSnapshot(
                    MonitoringStatus.CHECK_REQUIRED,
                    null,
                    changedAt(before, MonitoringStatus.CHECK_REQUIRED, frame.capturedAt()),
                    frame.capturedAt(),
                    before.lastValidCapturedAt(),
                    frame.receivedAt(),
                    episodes);
            return new EngineResult(before, after, Outcome.APPLIED, closed, gapReset);
        }

        FrameClassifier.Classification classification = FrameClassifier.classifyDetailed(frame.categories());
        Set<Behavior> detected = classification.detected();
        Set<Behavior> undetermined = classification.undetermined();

        // 판단 보류(UNKNOWN)가 이어져 이 행동을 maxFrameGap 넘게 관찰하지 못했으면 기존 구간을 끊는다.
        // 보류 기간이 지속 시간에 포함되어 비몰입이 쌓이는 것을 막는다. 보류가 없으면 위의 간격 규칙과 같은 결과다.
        for (Behavior behavior : List.copyOf(episodes.keySet())) {
            if (undetermined.contains(behavior)) {
                continue;
            }
            EpisodeState ep = episodes.get(behavior);
            if (Duration.between(ep.lastObservedAt(), frame.capturedAt()).compareTo(config.maxFrameGap()) > 0) {
                episodes.remove(behavior);
                closed.add(new ClosedEpisode(ep, ep.lastSeenAt(), EpisodeEndReason.DATA_GAP));
            }
        }

        for (Behavior behavior : detected) {
            EpisodeState current = episodes.get(behavior);
            episodes.put(behavior, current == null ? EpisodeState.start(behavior, frame) : current.seen(frame));
        }
        for (Behavior behavior : List.copyOf(episodes.keySet())) {
            if (detected.contains(behavior) || undetermined.contains(behavior)) {
                continue; // 감지됨 또는 판단 보류: 구간을 늘리거나 유지만 한다
            }
            EpisodeState missed = episodes.get(behavior).missed(frame.capturedAt());
            if (missed.missStreak() >= config.normalFramesToClose()) {
                episodes.remove(behavior);
                closed.add(new ClosedEpisode(missed, frame.capturedAt(), EpisodeEndReason.NORMAL_RETURN));
            } else {
                episodes.put(behavior, missed);
            }
        }

        // 처음 비몰입 수준에 도달한 구간은 확정 시점 프레임을 기록한다(근거 이미지 CONFIRMATION).
        for (Behavior behavior : List.copyOf(episodes.keySet())) {
            EpisodeState ep = episodes.get(behavior);
            if (!ep.confirmed() && levelOf(ep) == MonitoringStatus.NON_FOCUSED) {
                episodes.put(behavior, ep.confirm(frame));
            }
        }

        MonitoringStatus status = MonitoringStatus.FOCUSED;
        for (EpisodeState ep : episodes.values()) {
            status = MonitoringStatus.stronger(status, levelOf(ep));
        }
        Behavior reason = status == MonitoringStatus.FOCUSED ? null : selectReason(episodes, status);

        MonitoringSnapshot after = new MonitoringSnapshot(
                status,
                reason,
                changedAt(before, status, frame.capturedAt()),
                frame.capturedAt(),
                frame.capturedAt(),
                frame.receivedAt(),
                episodes);
        return new EngineResult(before, after, Outcome.APPLIED, closed, gapReset);
    }

    /**
     * 수신이 끊긴 학생을 CHECK_REQUIRED 로 바꾼다(서버 수신 시각 기준).
     * 구간은 지우지 않으며, 다음 유효 프레임이 maxFrameGap 을 넘기면 그때 끊긴다.
     */
    public EngineResult markStaleIfNeeded(MonitoringSnapshot before, Instant now) {
        if (before.lastReceivedAt() == null
                || before.status() == MonitoringStatus.CHECK_REQUIRED
                || Duration.between(before.lastReceivedAt(), now).compareTo(config.staleAfter()) <= 0) {
            return new EngineResult(before, before, Outcome.UNCHANGED, List.of(), false);
        }
        MonitoringSnapshot after = new MonitoringSnapshot(
                MonitoringStatus.CHECK_REQUIRED, null, now,
                before.lastCapturedAt(), before.lastValidCapturedAt(), before.lastReceivedAt(), before.episodes());
        return new EngineResult(before, after, Outcome.MARKED_STALE, List.of(), false);
    }

    /** 세션 종료·재시작·휴식 시 판정을 초기화한다. */
    public EngineResult reset(MonitoringSnapshot before, Instant at) {
        List<ClosedEpisode> closed = new ArrayList<>();
        for (EpisodeState ep : before.episodes().values()) {
            closed.add(new ClosedEpisode(ep, at, EpisodeEndReason.SESSION_RESET));
        }
        MonitoringSnapshot after = new MonitoringSnapshot(
                MonitoringStatus.FOCUSED, null,
                before.status() == MonitoringStatus.FOCUSED ? before.statusChangedAt() : at,
                null, null, null, Map.of());
        return new EngineResult(before, after, Outcome.RESET, closed, false);
    }

    /** 행동 구간 하나의 수준. 경계값은 포함한다(지속 시간 == 기준 → 전환). */
    public MonitoringStatus levelOf(EpisodeState ep) {
        BehaviorThreshold t = config.threshold(ep.behavior());
        Duration d = ep.duration();
        if (t.nonFocusAfter() != null && d.compareTo(t.nonFocusAfter()) >= 0) {
            return MonitoringStatus.NON_FOCUSED;
        }
        if (t.suspectAfter() != null && d.compareTo(t.suspectAfter()) >= 0) {
            return MonitoringStatus.SUSPECTED;
        }
        return MonitoringStatus.FOCUSED;
    }

    /** 화면 설명용 진행 상황(지속 시간이 긴 순). */
    public List<BehaviorProgress> progress(MonitoringSnapshot snapshot) {
        List<BehaviorProgress> list = new ArrayList<>();
        for (EpisodeState ep : snapshot.episodes().values()) {
            BehaviorThreshold t = config.threshold(ep.behavior());
            list.add(new BehaviorProgress(
                    ep.behavior(),
                    ep.startedAt(),
                    ep.lastSeenAt(),
                    ep.duration().toSeconds(),
                    t.suspectAfter() == null ? null : t.suspectAfter().toSeconds(),
                    t.nonFocusAfter() == null ? null : t.nonFocusAfter().toSeconds(),
                    levelOf(ep),
                    ep.inGrace()));
        }
        list.sort(Comparator.comparingLong(BehaviorProgress::durationSeconds).reversed()
                .thenComparingInt(p -> config.priorityIndex(p.behavior())));
        return list;
    }

    private Behavior selectReason(Map<Behavior, EpisodeState> episodes, MonitoringStatus status) {
        Comparator<EpisodeState> byPriority = Comparator.comparingInt(ep -> config.priorityIndex(ep.behavior()));
        Comparator<EpisodeState> order = config.reasonPolicy() == ReasonPolicy.LONGEST_DURATION
                ? Comparator.comparing(EpisodeState::duration).reversed().thenComparing(byPriority)
                : byPriority;
        return episodes.values().stream()
                .filter(ep -> levelOf(ep) == status)
                .min(order)
                .map(EpisodeState::behavior)
                .orElse(null);
    }

    private static Instant changedAt(MonitoringSnapshot before, MonitoringStatus next, Instant at) {
        if (before.statusChangedAt() == null || before.status() != next) {
            return at;
        }
        return before.statusChangedAt();
    }
}
