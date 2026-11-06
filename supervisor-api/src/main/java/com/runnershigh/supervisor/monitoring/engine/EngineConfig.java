package com.runnershigh.supervisor.monitoring.engine;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 판정 기준. 모든 값은 팀 승인 전 "제안값"이며 application.yml 에서 바꾼다.
 *
 * @param thresholds          행동별 의심/비몰입 전환 시간
 * @param normalFramesToClose 해당 행동이 연속 몇 프레임 미검출이면 구간 종료(제안: 2, 1장은 일시 미검출로 유지)
 * @param maxFrameGap         유효 프레임 간 캡처 간격이 이보다 길면 기존 구간을 끊는다(무한 누적 방지)
 * @param staleAfter          마지막 수신 후 이 시간 동안 프레임이 없으면 CHECK_REQUIRED
 * @param reasonPolicy        대표 사유 선택 방식
 * @param reasonPriority      동률/우선순위 판단 순서
 */
public record EngineConfig(
        Map<Behavior, BehaviorThreshold> thresholds,
        int normalFramesToClose,
        Duration maxFrameGap,
        Duration staleAfter,
        ReasonPolicy reasonPolicy,
        List<Behavior> reasonPriority) {

    public EngineConfig {
        Objects.requireNonNull(thresholds, "thresholds");
        EnumMap<Behavior, BehaviorThreshold> copy = new EnumMap<>(Behavior.class);
        for (Behavior b : Behavior.values()) {
            copy.put(b, thresholds.getOrDefault(b, BehaviorThreshold.none()));
        }
        if (copy.get(Behavior.AMBIGUOUS).nonFocusAfter() != null) {
            throw new IllegalArgumentException("AMBIGUOUS 는 단독으로 비몰입 전환할 수 없습니다");
        }
        thresholds = Map.copyOf(copy);
        if (normalFramesToClose < 1) {
            throw new IllegalArgumentException("normalFramesToClose 는 1 이상이어야 합니다");
        }
        Objects.requireNonNull(maxFrameGap, "maxFrameGap");
        Objects.requireNonNull(staleAfter, "staleAfter");
        Objects.requireNonNull(reasonPolicy, "reasonPolicy");
        reasonPriority = reasonPriority == null || reasonPriority.isEmpty()
                ? List.of(Behavior.PHONE_USAGE, Behavior.LYING_DOWN, Behavior.ABSENCE, Behavior.AMBIGUOUS)
                : List.copyOf(reasonPriority);
    }

    /** CLAUDE.md §3.2 의 초기 제안값. 애매한 행동의 의심 기준은 미확정이므로 꺼 둔다. */
    public static EngineConfig defaults() {
        return new EngineConfig(
                Map.of(
                        Behavior.ABSENCE, BehaviorThreshold.of(120, 300),
                        Behavior.LYING_DOWN, BehaviorThreshold.of(60, 180),
                        Behavior.PHONE_USAGE, BehaviorThreshold.of(60, 180),
                        Behavior.AMBIGUOUS, BehaviorThreshold.none()),
                2,
                Duration.ofSeconds(60),
                Duration.ofSeconds(60),
                ReasonPolicy.LONGEST_DURATION,
                List.of(Behavior.PHONE_USAGE, Behavior.LYING_DOWN, Behavior.ABSENCE, Behavior.AMBIGUOUS));
    }

    public BehaviorThreshold threshold(Behavior behavior) {
        return thresholds.get(behavior);
    }

    int priorityIndex(Behavior behavior) {
        int i = reasonPriority.indexOf(behavior);
        return i < 0 ? Integer.MAX_VALUE : i;
    }
}
