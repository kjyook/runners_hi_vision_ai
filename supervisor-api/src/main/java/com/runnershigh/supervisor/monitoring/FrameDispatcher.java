package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.vision.PendingFrameRef;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
 *
 * <h2>판정 오류 처리</h2>
 * <ul>
 *   <li>데이터 형식 오류(INVALID_DATA) → 즉시 FAILED_INVALID_DATA, 분류되지 않은 오류 → FAILED. 재시도하지 않고 다음 프레임으로 넘어간다.</li>
 *   <li>일시적 서버 오류(TRANSIENT) → 프레임을 PENDING 으로 두고 대기 후 다시 시도한다(최대 시도 횟수 제한, 지수 대기).
 *       그동안 같은 학생의 뒤 프레임도 기다린다. 먼저 넘기면 재시도한 프레임이 역순(IGNORED_OUT_OF_ORDER)이 되어
 *       사실상 버려지므로, 캡처 순서를 지키는 쪽을 택했다. 대기는 타이머로 예약하므로 레인 스레드를 막지 않는다.</li>
 *   <li>한도를 넘으면 FAILED_RETRY_EXHAUSTED 로 닫고 다음 프레임으로 넘어간다.</li>
 * </ul>
 *
 * <h2>실패한 프레임이 이후 판정에 미치는 영향</h2>
 * FAILED_* 프레임은 엔진에 넣지 않는다 = 그 시각의 관찰이 없는 것과 같다.
 * <ul>
 *   <li>상태·구간은 바뀌지 않는다(실패를 비몰입·정상·확인 필요 어느 쪽으로도 세지 않음).</li>
 *   <li>다음 유효 프레임까지 간격이 max-frame-gap 을 넘으면 엔진이 진행 중 구간을 DATA_GAP 으로 끊는다.</li>
 *   <li>실패가 stale-after 이상 이어지면 마지막 수신 시각이 갱신되지 않아 수신 끊김 점검이 CHECK_REQUIRED 로 바꾼다.</li>
 *   <li>근거 이미지 후보(APPLIED 만)에서 빠진다.</li>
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
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> retryTimers = new ConcurrentHashMap<>();
    private final ScheduledExecutorService retryTimer;
    private final FrameRetryPolicy retryPolicy;
    private final Duration laneTaskTimeout;
    private final Clock clock;

    public FrameDispatcher(MonitoringService monitoring, VisionFrameRepository frames, MonitoringProperties properties,
                           Clock clock) {
        this.monitoring = monitoring;
        this.frames = frames;
        this.retryPolicy = properties.effectiveRetryPolicy();
        this.laneTaskTimeout = properties.effectiveSessionChangeTimeout();
        this.clock = clock;
        this.retryTimer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "frame-retry-timer");
            t.setDaemon(true);
            return t;
        });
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
                drain(studentId, false);
            });
        } catch (RejectedExecutionException ex) {
            flag.set(false);
            log.warn("판정 대기열이 가득 차 주기 점검으로 미룹니다: studentId={}", studentId);
        }
    }

    /**
     * 세션 변경처럼 프레임 처리와 순서가 섞이면 안 되는 작업을 같은 레인에서 실행하고 결과를 기다린다.
     * <p>대기 시간(monitoring.async.session-change-timeout)을 넘기면:</p>
     * <ul>
     *   <li>아직 시작 전이면 작업을 취소한다. 이후 레인이 그 작업을 꺼내도 실행하지 않는다 → CANCELLED_NOT_STARTED</li>
     *   <li>이미 실행 중이면 끊지 않고 끝까지 실행한다 → STILL_RUNNING. 결과는 상태 조회로 확인한다.</li>
     * </ul>
     * "시작"은 앞선 프레임을 모두 반영한 뒤 task 를 부르기 직전이다. 시작과 취소는 한 상태 값의 비교·교체로 결정하므로
     * 둘 중 하나만 일어난다(취소했는데 실행되거나, 실행 중인데 취소로 응답하는 경우가 없음).
     */
    public <T> LaneResult<T> runInLane(long studentId, Callable<T> task) {
        AtomicReference<LaneTaskState> state = new AtomicReference<>(LaneTaskState.QUEUED);
        ThreadPoolExecutor lane = lane(studentId);
        Future<T> future;
        try {
            future = lane.submit(() -> {
                drain(studentId, true); // 먼저 도착한 프레임을 끝까지 확정한 뒤 실행(재시도 대기 프레임도 지금 마무리)
                if (!state.compareAndSet(LaneTaskState.QUEUED, LaneTaskState.RUNNING)) {
                    return null; // 호출 측이 대기 시간을 넘겨 이미 취소했다
                }
                try {
                    T value = task.call();
                    state.compareAndSet(LaneTaskState.RUNNING, LaneTaskState.DONE);
                    return value;
                } catch (Exception ex) {
                    if (!state.compareAndSet(LaneTaskState.RUNNING, LaneTaskState.DONE)) {
                        // ABANDONED: 응답은 이미 202 로 나갔으므로 여기서만 실패를 알 수 있다
                        log.error("대기 시간을 넘겨 계속 실행한 레인 작업이 실패했습니다: studentId={}", studentId, ex);
                    }
                    throw ex;
                }
            });
        } catch (RejectedExecutionException ex) {
            throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "BUSY", "잠시 후 다시 시도하세요.");
        }
        try {
            return LaneResult.completed(future.get(laneTaskTimeout.toMillis(), TimeUnit.MILLISECONDS));
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(ex.getCause());
        } catch (TimeoutException ex) {
            return giveUp(lane, future, state, studentId);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            giveUp(lane, future, state, studentId);
            throw new IllegalStateException(ex);
        }
    }

    private <T> LaneResult<T> giveUp(ThreadPoolExecutor lane, Future<T> future,
                                     AtomicReference<LaneTaskState> state, long studentId) {
        if (state.compareAndSet(LaneTaskState.QUEUED, LaneTaskState.CANCELLED)) {
            future.cancel(false);
            lane.remove((Runnable) future); // 대기열 자리도 바로 비운다
            log.warn("레인 작업이 시작 전에 대기 시간을 넘겨 취소했습니다: studentId={}", studentId);
            return LaneResult.cancelledNotStarted();
        }
        if (state.compareAndSet(LaneTaskState.RUNNING, LaneTaskState.ABANDONED)) {
            log.warn("레인 작업이 대기 시간을 넘겼지만 실행 중이라 끝까지 진행합니다: studentId={}", studentId);
            return LaneResult.stillRunning();
        }
        // DONE: 대기 시간 직후 끝났다(성공·실패 모두). 결과를 그대로 돌려준다
        try {
            return LaneResult.completed(future.get());
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(ex.getCause());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return LaneResult.stillRunning();
        }
    }

    private enum LaneTaskState { QUEUED, RUNNING, DONE, CANCELLED, ABANDONED }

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

    /**
     * 그 학생의 PENDING 을 캡처 순서대로 처리한다.
     *
     * @param flush true 면 재시도 대기 중인 프레임도 지금 시도하고, 일시적 오류가 다시 나면 더 기다리지 않고
     *              FAILED_RETRY_EXHAUSTED 로 닫는다(세션 변경 전에 앞선 프레임을 확정하기 위함).
     */
    void drain(long studentId, boolean flush) {
        for (;;) {
            List<PendingFrameRef> queue = frames.findPendingQueue(studentId, PageRequest.of(0, BATCH));
            if (queue.isEmpty()) {
                return;
            }
            for (PendingFrameRef head : queue) {
                if (!flush && head.waitingUntil(clock.instant())) {
                    scheduleRetry(studentId, head.nextAttemptAt()); // 순서 유지: 뒤 프레임도 함께 기다린다
                    return;
                }
                if (!process(head.id(), flush, studentId)) {
                    return;
                }
            }
        }
    }

    /** @return false 면 이 학생의 처리를 멈춘다(재시도 대기 중이거나 실패를 기록하지 못함). */
    private boolean process(long frameRowId, boolean flush, long studentId) {
        try {
            monitoring.applyPending(frameRowId);
            return true;
        } catch (RuntimeException ex) {
            FrameFailureKind kind = FrameFailureClassifier.classify(ex);
            FailureDecision decision;
            try {
                decision = monitoring.recordFailure(frameRowId, kind, ex, retryPolicy, flush);
            } catch (RuntimeException recordError) {
                // DB 자체가 응답하지 않는 경우: 프레임은 PENDING 으로 남아 주기 점검에서 다시 처리된다.
                log.error("프레임 실패를 기록하지 못해 이 학생의 처리를 멈춥니다: frameRowId={}, kind={}",
                        frameRowId, kind, recordError);
                return false;
            }
            if (decision.retrying()) {
                log.warn("일시적 오류, 재시도 예약: frameRowId={}, retryAt={}, cause={}",
                        frameRowId, decision.retryAt(), FrameFailureClassifier.describe(kind, ex));
                scheduleRetry(studentId, decision.retryAt());
                return false;
            }
            if (decision.outcome() != null) {
                log.error("프레임 판정 실패: frameRowId={}, outcome={}", frameRowId, decision.outcome(), ex);
            }
            return true;
        }
    }

    /** retryAt 에 그 학생 작업을 다시 예약한다. 이미 예약된 타이머가 있으면 그대로 둔다. */
    private void scheduleRetry(long studentId, Instant retryAt) {
        // 1ms 올림: 타이머가 retryAt 직전에 깨어나 대기 판정을 반복하지 않도록
        long delayMs = Math.max(0L, Duration.between(clock.instant(), retryAt).toMillis() + 1);
        retryTimers.compute(studentId, (id, existing) -> {
            if (existing != null && !existing.isDone()) {
                return existing;
            }
            try {
                return retryTimer.schedule(() -> {
                    retryTimers.remove(id);
                    dispatch(id);
                }, delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ex) {
                return null; // 종료 중: 주기 점검이 다시 처리한다
            }
        });
    }

    private ThreadPoolExecutor lane(long studentId) {
        return lanes[(int) Math.floorMod(studentId, (long) lanes.length)];
    }

    @Override
    public void destroy() throws InterruptedException {
        retryTimer.shutdownNow();
        for (ThreadPoolExecutor lane : lanes) {
            lane.shutdown();
        }
        for (ThreadPoolExecutor lane : lanes) {
            lane.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
