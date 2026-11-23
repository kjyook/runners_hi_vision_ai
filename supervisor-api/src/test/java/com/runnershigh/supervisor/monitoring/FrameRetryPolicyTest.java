package com.runnershigh.supervisor.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FrameRetryPolicyTest {

    @Test
    void 대기는_두_배씩_늘고_최대값을_넘지_않는다() {
        FrameRetryPolicy policy = new FrameRetryPolicy(6, Duration.ofSeconds(2), Duration.ofSeconds(10));
        assertEquals(Optional.of(Duration.ofSeconds(2)), policy.delayAfter(1));
        assertEquals(Optional.of(Duration.ofSeconds(4)), policy.delayAfter(2));
        assertEquals(Optional.of(Duration.ofSeconds(8)), policy.delayAfter(3));
        assertEquals(Optional.of(Duration.ofSeconds(10)), policy.delayAfter(4));
        assertEquals(Optional.of(Duration.ofSeconds(10)), policy.delayAfter(5));
    }

    @Test
    void 시도_횟수가_한도에_닿으면_더_재시도하지_않는다() {
        FrameRetryPolicy policy = FrameRetryPolicy.defaults(); // 3회
        assertTrue(policy.delayAfter(2).isPresent());
        assertTrue(policy.delayAfter(3).isEmpty());
        assertTrue(new FrameRetryPolicy(1, Duration.ZERO, Duration.ZERO).delayAfter(1).isEmpty());
    }

    @Test
    void 잘못된_설정은_거부한다() {
        assertThrows(IllegalArgumentException.class, () -> new FrameRetryPolicy(0, Duration.ZERO, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new FrameRetryPolicy(3, Duration.ofSeconds(5), Duration.ofSeconds(1)));
    }

    @Test
    void 설정이_없으면_기본값() {
        MonitoringProperties props = new MonitoringProperties(null, null, null, null, null, null, null, null, null);
        assertEquals(FrameRetryPolicy.defaults(), props.effectiveRetryPolicy());
        MonitoringProperties partial = new MonitoringProperties(null, null, null, null, null, null, null, null,
                new MonitoringProperties.AsyncProperties(null, null, null,
                        new MonitoringProperties.RetryProperties(5, null, null), null));
        assertEquals(5, partial.effectiveRetryPolicy().maxAttempts());
        assertEquals(Duration.ofSeconds(2), partial.effectiveRetryPolicy().initialBackoff());
    }
}
