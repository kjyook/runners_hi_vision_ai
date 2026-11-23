package com.runnershigh.supervisor.monitoring.engine;

import java.time.Duration;

/**
 * 행동별 지속 시간 기준. null 은 "해당 전환 없음".
 * 지속 시간 = 첫 감지 캡처 시각 ~ 마지막 감지 캡처 시각. 경계값은 포함(>=)한다.
 */
public record BehaviorThreshold(Duration suspectAfter, Duration nonFocusAfter) {

    public BehaviorThreshold {
        if (suspectAfter != null && suspectAfter.isNegative()) {
            throw new IllegalArgumentException("suspectAfter 는 음수일 수 없습니다");
        }
        if (nonFocusAfter != null && nonFocusAfter.isNegative()) {
            throw new IllegalArgumentException("nonFocusAfter 는 음수일 수 없습니다");
        }
        if (suspectAfter != null && nonFocusAfter != null && nonFocusAfter.compareTo(suspectAfter) < 0) {
            throw new IllegalArgumentException("nonFocusAfter 는 suspectAfter 이상이어야 합니다");
        }
    }

    public static BehaviorThreshold of(long suspectSeconds, long nonFocusSeconds) {
        return new BehaviorThreshold(Duration.ofSeconds(suspectSeconds), Duration.ofSeconds(nonFocusSeconds));
    }

    public static BehaviorThreshold none() {
        return new BehaviorThreshold(null, null);
    }
}
