package com.runnershigh.supervisor.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.runnershigh.supervisor.vision.VisionFrameRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 세션 변경 등 레인 작업의 대기 시간 초과: 시작 전이면 취소(실행 안 됨), 실행 중이면 끝까지 실행 */
class FrameDispatcherLaneTest {

    private final FrameDispatcher dispatcher = new FrameDispatcher(mock(MonitoringService.class),
            mock(VisionFrameRepository.class),
            new MonitoringProperties(null, null, null, null, null, null, null, null,
                    new MonitoringProperties.AsyncProperties(1, null, null, null, Duration.ofMillis(200))),
            Clock.systemUTC());

    @AfterEach
    void tearDown() throws InterruptedException {
        dispatcher.destroy();
    }

    @Test
    void 대기_시간_안에_끝나면_결과를_돌려준다() {
        LaneResult<String> r = dispatcher.runInLane(1L, () -> "done");
        assertEquals(LaneResult.Status.COMPLETED, r.status());
        assertEquals("done", r.value());
    }

    @Test
    void 시작_전에_대기_시간을_넘기면_취소되고_나중에도_실행되지_않는다() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blockerStarted = new CountDownLatch(1);
        // 레인이 1개라 앞 작업이 끝나기 전에는 다음 작업이 시작하지 못한다
        CompletableFuture<LaneResult<Void>> blocker = CompletableFuture.supplyAsync(() -> dispatcher.runInLane(1L, () -> {
            blockerStarted.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }));
        assertTrue(blockerStarted.await(2, TimeUnit.SECONDS));

        AtomicBoolean ran = new AtomicBoolean(false);
        LaneResult<Void> r = dispatcher.runInLane(2L, () -> {
            ran.set(true);
            return null;
        });
        assertEquals(LaneResult.Status.CANCELLED_NOT_STARTED, r.status());

        release.countDown();
        blocker.get(5, TimeUnit.SECONDS);
        // 레인이 비어도 취소된 작업은 실행되지 않는다
        assertEquals(LaneResult.Status.COMPLETED, dispatcher.runInLane(3L, () -> null).status());
        assertFalse(ran.get());
    }

    @Test
    void 실행_중에_대기_시간을_넘기면_취소하지_않고_끝까지_실행한다() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean(false);
        LaneResult<Void> r = dispatcher.runInLane(1L, () -> {
            release.await(5, TimeUnit.SECONDS);
            finished.set(true);
            return null;
        });
        assertEquals(LaneResult.Status.STILL_RUNNING, r.status());
        release.countDown();
        assertEquals(LaneResult.Status.COMPLETED, dispatcher.runInLane(1L, () -> null).status()); // 같은 레인: 앞 작업 뒤에 실행
        assertTrue(finished.get());
    }
}
