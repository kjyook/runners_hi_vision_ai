package com.runnershigh.service.supervision.engine;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 실시간 상태·알림 판정 기준(ADR-0011 결정 7). 값은 설정에서 바꾼다. 하루 보고·관리 후보는 팀 15분 기준을 따로 쓴다.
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
        thresholds = Map.copyOf(copy);
        if (normalFramesToClose < 1) {
            throw new IllegalArgumentException("normalFramesToClose 는 1 이상이어야 합니다");
        }
        Objects.requireNonNull(maxFrameGap, "maxFrameGap");
        Objects.requireNonNull(staleAfter, "staleAfter");
        Objects.requireNonNull(reasonPolicy, "reasonPolicy");
        reasonPriority = reasonPriority == null || reasonPriority.isEmpty()
                ? List.of(Behavior.PHONE_USAGE, Behavior.LYING_DOWN, Behavior.ABSENCE)
                : List.copyOf(reasonPriority);
    }

    /** 실시간 판정 기본값(ADR-0011 결정 7). 이탈 120/300초, 엎드림·폰 60/180초. */
    public static EngineConfig defaults() {
        return new EngineConfig(
                Map.of(
                        Behavior.ABSENCE, BehaviorThreshold.of(120, 300),
                        Behavior.LYING_DOWN, BehaviorThreshold.of(60, 180),
                        Behavior.PHONE_USAGE, BehaviorThreshold.of(60, 180)),
                2,
                Duration.ofSeconds(60),
                Duration.ofSeconds(60),
                ReasonPolicy.LONGEST_DURATION,
                List.of(Behavior.PHONE_USAGE, Behavior.LYING_DOWN, Behavior.ABSENCE));
    }

    public BehaviorThreshold threshold(Behavior behavior) {
        return thresholds.get(behavior);
    }

    int priorityIndex(Behavior behavior) {
        int i = reasonPriority.indexOf(behavior);
        return i < 0 ? Integer.MAX_VALUE : i;
    }
}
