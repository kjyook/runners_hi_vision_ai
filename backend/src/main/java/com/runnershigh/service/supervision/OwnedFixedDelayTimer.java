package com.runnershigh.service.supervision;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 감독관·학생 내비게이션 정리 작업 전용 타이머. 팀 공용 {@code taskScheduler}·{@code @EnableScheduling}에 작업을 등록하지 않아
 * 팀 보고 발행 작업의 일정·재시도 등록과 섞이지 않는다(SPEC-018-WI-03/04).
 */
public final class OwnedFixedDelayTimer implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OwnedFixedDelayTimer.class);
    private final ScheduledExecutorService executor;

    public OwnedFixedDelayTimer(String threadName, Duration delay, Runnable task) {
        if (delay.isNegative() || delay.isZero()) throw new IllegalArgumentException("delay");
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
        long ms = delay.toMillis();
        executor.scheduleWithFixedDelay(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.warn("{} 실행 실패(다음 주기에 다시 시도)", threadName, e);
            }
        }, ms, ms, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
