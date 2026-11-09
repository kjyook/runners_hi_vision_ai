package com.runnershigh.supervisor.monitoring;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * 일시적 오류의 재시도 정책. maxAttempts 는 첫 시도를 포함한 전체 시도 횟수다.
 * 대기 시간은 initialBackoff 부터 두 배씩 늘리고 maxBackoff 를 넘지 않는다.
 */
public record FrameRetryPolicy(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {

    public FrameRetryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts 는 1 이상이어야 합니다");
        }
        Objects.requireNonNull(initialBackoff, "initialBackoff");
        Objects.requireNonNull(maxBackoff, "maxBackoff");
        if (initialBackoff.isNegative() || maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("0 ≤ initialBackoff ≤ maxBackoff 여야 합니다");
        }
    }

    public static FrameRetryPolicy defaults() {
        return new FrameRetryPolicy(3, Duration.ofSeconds(2), Duration.ofSeconds(30));
    }

    /**
     * @param failedAttempts 이번 실패까지 포함한 시도 횟수(1부터)
     * @return 다시 시도까지 기다릴 시간. 한도를 넘었으면 비어 있다.
     */
    public Optional<Duration> delayAfter(int failedAttempts) {
        if (failedAttempts >= maxAttempts) {
            return Optional.empty();
        }
        Duration delay = initialBackoff;
        for (int i = 1; i < failedAttempts && delay.compareTo(maxBackoff) < 0; i++) {
            delay = delay.multipliedBy(2);
        }
        return Optional.of(delay.compareTo(maxBackoff) > 0 ? maxBackoff : delay);
    }
}
