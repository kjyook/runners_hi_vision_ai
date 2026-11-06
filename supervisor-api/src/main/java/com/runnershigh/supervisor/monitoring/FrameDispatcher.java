package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.common.ApiException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import com.runnershigh.supervisor.vision.VisionFrameRepository;

/**
 * 프레임 판정 비동기 처리기.
 * <ul>
 *   <li>레인 = 단일 스레드 실행기 N개. 학생 ID 로 레인을 고르므로 같은 학생은 항상 한 줄로, 다른 학생은 병렬로 처리된다.</li>
 *   <li>작업 내용은 "그 학생의 PENDING 프레임을 캡처 순서대로 모두 처리" 이다. 예약 신호가 여러 번 와도 한 번으로 합친다.</li>
 *   <li>대기열이 넘치거나 서버가 재시작되어도 프레임은 DB 에 PENDING 으로 남아 있어 주기 점검·기동 시 다시 처리한다.</li>
 * </ul>
 */
@Component
public class FrameDispatcher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(FrameDispatcher.class);
    private static final int BATCH = 50;

    private final MonitoringService monitoring;
    private final VisionFrameRepository frames;
    private final ThreadPoolExecutor[] lanes;
    private final ConcurrentHashMap<Long, AtomicBoolean> scheduled = new ConcurrentHashMap<>();

    public FrameDispatcher(MonitoringService monitoring, VisionFrameRepository frames, MonitoringProperties properties) {
        this.monitoring = monitoring;
        this.frames = frames;
        int count = properties.effectiveLanes();
        this.lanes = new ThreadPoolExecutor[count];
        for (int i = 0; i < count; i++) {
            int index = i;
            lanes[i] = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(properties.effectiveQueueCapacity()),
                    r -> {
                        Thread t = new Thread(r, "frame-lane-" + index);
                        t.setDaemon(true);
                        return t;
                    });
        }
    }

    /** 수신 트랜잭션이 커밋된 뒤에만 예약한다(커밋 전 PENDING 행은 다른 스레드에서 보이지 않음). */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onFramesAccepted(MonitoringEvents.FramesAccepted e) {
        dispatch(e.studentId());
    }

    public void dispatch(long studentId) {
        AtomicBoolean flag = scheduled.computeIfAbsent(studentId, id -> new AtomicBoolean(false));
        if (!flag.compareAndSet(false, true)) {
            return; // 이미 예약됨: 그 작업이 새 프레임까지 처리한다
        }
        try {
            lane(studentId).execute(() -> {
                flag.set(false); // 처리 중에 들어온 신호는 다음 작업으로 다시 예약된다
                drain(studentId);
            });
        } catch (RejectedExecutionException ex) {
            flag.set(false);
            log.warn("판정 대기열이 가득 차 주기 점검으로 미룹니다: studentId={}", studentId);
        }
    }

    /** 세션 변경처럼 프레임 처리와 순서가 섞이면 안 되는 작업을 같은 레인에서 실행하고 결과를 기다린다. */
    public <T> T runInLane(long studentId, Callable<T> task) {
        Future<T> future;
        try {
            future = lane(studentId).submit(() -> {
                drain(studentId); // 먼저 도착한 프레임을 끝까지 반영한 뒤 실행
                return task.call();
            });
        } catch (RejectedExecutionException ex) {
            throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "BUSY", "잠시 후 다시 시도하세요.");
        }
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(ex.getCause());
        } catch (TimeoutException ex) {
            throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "BUSY", "처리가 지연되고 있습니다.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    /** 서버 기동 시 남아 있는 PENDING 프레임 처리 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        recoverPending();
    }

    @Scheduled(fixedDelayString = "${monitoring.async.recovery-interval:PT30S}",
            initialDelayString = "${monitoring.async.recovery-interval:PT30S}")
    public void recoverPending() {
        List<Long> studentIds = frames.findStudentsWithPending();
        for (Long id : studentIds) {
            dispatch(id);
        }
    }

    private void drain(long studentId) {
        for (;;) {
            List<Long> ids = frames.findPendingIds(studentId, PageRequest.of(0, BATCH));
            if (ids.isEmpty()) {
                return;
            }
            for (Long id : ids) {
                try {
                    monitoring.applyPending(id);
                } catch (RuntimeException ex) {
                    // 한 프레임의 오류로 그 학생의 처리가 멈추지 않도록 실패로 표시하고 넘어간다.
                    log.error("프레임 판정 실패: frameRowId={}", id, ex);
                    monitoring.markFailed(id);
                }
            }
        }
    }

    private ThreadPoolExecutor lane(long studentId) {
        return lanes[(int) Math.floorMod(studentId, (long) lanes.length)];
    }

    @Override
    public void destroy() throws InterruptedException {
        for (ThreadPoolExecutor lane : lanes) {
            lane.shutdown();
        }
        for (ThreadPoolExecutor lane : lanes) {
            lane.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
