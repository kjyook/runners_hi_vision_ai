package com.runnershigh.supervisor.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.runnershigh.supervisor.alert.AlertService;
import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.EngineConfig;
import com.runnershigh.supervisor.monitoring.engine.FrameStatus;
import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import com.runnershigh.supervisor.student.StudentRepository;
import com.runnershigh.supervisor.vision.FrameOutcome;
import com.runnershigh.supervisor.vision.InvalidFrameDataException;
import com.runnershigh.supervisor.vision.MonitoringSessionRepository;
import com.runnershigh.supervisor.vision.PendingFrameRef;
import com.runnershigh.supervisor.vision.VisionFrame;
import com.runnershigh.supervisor.vision.VisionFrameRepository;
import com.runnershigh.supervisor.vision.VisionImageRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;

/** 판정 실패: 실패 기록(recordFailure)과 레인 처리(drain)의 재시도·순서 유지 */
class FrameFailureHandlingTest {

    static final Instant NOW = Instant.parse("2026-11-09T01:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final FrameRetryPolicy POLICY = new FrameRetryPolicy(3, Duration.ofSeconds(2), Duration.ofSeconds(30));
    static final long STUDENT = 102L;

    private final VisionFrameRepository frames = mock(VisionFrameRepository.class);
    private FrameDispatcher dispatcher;

    @AfterEach
    void tearDown() throws InterruptedException {
        if (dispatcher != null) {
            dispatcher.destroy();
        }
    }

    private MonitoringService service() {
        return new MonitoringService(mock(StudentRepository.class), mock(MonitoringSessionRepository.class), frames,
                mock(StudentMonitoringStateRepository.class), mock(BehaviorEpisodeRepository.class),
                mock(NonFocusEventRepository.class), mock(EventEvidenceImageRepository.class),
                mock(VisionImageRepository.class), mock(AlertService.class),
                new MonitoringEngine(EngineConfig.defaults()),
                new MonitoringProperties(null, null, null, null, null, null, null, null, null),
                mock(ApplicationEventPublisher.class), CLOCK);
    }

    private static VisionFrame pendingFrame(Categories categories) {
        return new VisionFrame("f1", STUDENT, "s1", NOW.minusSeconds(5), NOW.minusSeconds(4), FrameStatus.OK,
                categories, null, FrameOutcome.PENDING);
    }

    private FrameDispatcher dispatcher(MonitoringService monitoring) {
        dispatcher = new FrameDispatcher(monitoring, frames,
                new MonitoringProperties(null, null, null, null, null, null, null, null, null), CLOCK);
        return dispatcher;
    }

    // ------------------------------------------------------------------ recordFailure

    @Test
    void 일시적_오류는_PENDING_을_유지하고_지수_대기로_다음_시도를_예약한다() {
        VisionFrame f = pendingFrame(new Categories(true, false, false, true, true));
        when(frames.findById(1L)).thenReturn(Optional.of(f));
        MonitoringService service = service();
        CannotAcquireLockException lock = new CannotAcquireLockException("lock");

        FailureDecision first = service.recordFailure(1L, FrameFailureKind.TRANSIENT, lock, POLICY, false);
        assertEquals(NOW.plusSeconds(2), first.retryAt());
        FailureDecision second = service.recordFailure(1L, FrameFailureKind.TRANSIENT, lock, POLICY, false);
        assertEquals(NOW.plusSeconds(4), second.retryAt());
        assertEquals(FrameOutcome.PENDING, f.getOutcome());
        assertEquals(2, f.getAttemptCount());
        assertEquals("TRANSIENT:CannotAcquireLockException", f.getLastError());

        FailureDecision third = service.recordFailure(1L, FrameFailureKind.TRANSIENT, lock, POLICY, false);
        assertFalse(third.retrying());
        assertEquals(FrameOutcome.FAILED_RETRY_EXHAUSTED, f.getOutcome());
        assertEquals(3, f.getAttemptCount());
        assertNull(f.getNextAttemptAt());
    }

    @Test
    void 데이터_형식_오류와_분류_안_된_오류는_재시도하지_않는다() {
        VisionFrame invalid = pendingFrame(new Categories(true, false, false, true, true));
        VisionFrame bug = pendingFrame(new Categories(true, false, false, true, true));
        when(frames.findById(1L)).thenReturn(Optional.of(invalid));
        when(frames.findById(2L)).thenReturn(Optional.of(bug));
        MonitoringService service = service();

        assertEquals(FrameOutcome.FAILED_INVALID_DATA, service.recordFailure(1L, FrameFailureKind.INVALID_DATA,
                new InvalidFrameDataException("x"), POLICY, false).outcome());
        assertEquals(FrameOutcome.FAILED, service.recordFailure(2L, FrameFailureKind.UNEXPECTED,
                new IllegalStateException("bug"), POLICY, false).outcome());
        assertEquals(1, invalid.getAttemptCount());
    }

    @Test
    void 세션_변경_직전에는_남은_재시도를_소진한_것으로_닫는다() {
        VisionFrame f = pendingFrame(new Categories(true, false, false, true, true));
        when(frames.findById(1L)).thenReturn(Optional.of(f));

        FailureDecision d = service().recordFailure(1L, FrameFailureKind.TRANSIENT,
                new CannotAcquireLockException("lock"), POLICY, true);

        assertEquals(FrameOutcome.FAILED_RETRY_EXHAUSTED, d.outcome());
    }

    @Test
    void 이미_처리된_프레임은_기록하지_않는다() {
        VisionFrame f = pendingFrame(new Categories(true, false, false, true, true));
        f.markProcessed(FrameOutcome.APPLIED, NOW);
        when(frames.findById(1L)).thenReturn(Optional.of(f));

        FailureDecision d = service().recordFailure(1L, FrameFailureKind.TRANSIENT,
                new CannotAcquireLockException("lock"), POLICY, false);

        assertFalse(d.retrying());
        assertNull(d.outcome());
        assertEquals(FrameOutcome.APPLIED, f.getOutcome());
    }

    @Test
    void OK_프레임의_카테고리가_비어_있으면_데이터_형식_오류() {
        VisionFrame f = new VisionFrame("f1", STUDENT, "s1", NOW, NOW, FrameStatus.OK, null, null, FrameOutcome.PENDING);
        assertThrows(InvalidFrameDataException.class, f::categories);
        VisionFrame unavailable = new VisionFrame("f2", STUDENT, "s1", NOW, NOW, FrameStatus.UNAVAILABLE, null, null,
                FrameOutcome.PENDING);
        assertNull(unavailable.categories());
    }

    // ------------------------------------------------------------------ drain

    @Test
    void 일시적_오류가_나면_그_학생의_뒤_프레임은_처리하지_않고_기다린다() {
        MonitoringService monitoring = mock(MonitoringService.class);
        when(frames.findPendingQueue(eq(STUDENT), any()))
                .thenReturn(List.of(new PendingFrameRef(1L, null), new PendingFrameRef(2L, null)));
        CannotAcquireLockException lock = new CannotAcquireLockException("lock");
        doThrow(lock).when(monitoring).applyPending(1L);
        when(monitoring.recordFailure(eq(1L), eq(FrameFailureKind.TRANSIENT), eq(lock), any(), eq(false)))
                .thenReturn(FailureDecision.retryAt(NOW.plusSeconds(2)));

        dispatcher(monitoring).drain(STUDENT, false);

        verify(monitoring).applyPending(1L);
        verify(monitoring, never()).applyPending(2L); // 캡처 순서 유지
    }

    @Test
    void 재시도_시각_전에는_머리_프레임을_다시_시도하지_않는다() {
        MonitoringService monitoring = mock(MonitoringService.class);
        when(frames.findPendingQueue(eq(STUDENT), any()))
                .thenReturn(List.of(new PendingFrameRef(1L, NOW.plusSeconds(3)), new PendingFrameRef(2L, null)));

        dispatcher(monitoring).drain(STUDENT, false);

        verify(monitoring, never()).applyPending(anyLong());
    }

    @Test
    void 세션_변경_전_flush_는_대기_중인_프레임도_지금_시도한다() {
        MonitoringService monitoring = mock(MonitoringService.class);
        when(frames.findPendingQueue(eq(STUDENT), any()))
                .thenReturn(List.of(new PendingFrameRef(1L, NOW.plusSeconds(3))), List.of());

        dispatcher(monitoring).drain(STUDENT, true);

        verify(monitoring).applyPending(1L);
    }

    @Test
    void 데이터_형식_오류는_실패로_닫고_다음_프레임을_계속_처리한다() {
        MonitoringService monitoring = mock(MonitoringService.class);
        when(frames.findPendingQueue(eq(STUDENT), any()))
                .thenReturn(List.of(new PendingFrameRef(1L, null), new PendingFrameRef(2L, null)), List.of());
        InvalidFrameDataException invalid = new InvalidFrameDataException("x");
        doThrow(invalid).when(monitoring).applyPending(1L);
        when(monitoring.recordFailure(eq(1L), eq(FrameFailureKind.INVALID_DATA), eq(invalid), any(), anyBoolean()))
                .thenReturn(FailureDecision.closed(FrameOutcome.FAILED_INVALID_DATA));

        dispatcher(monitoring).drain(STUDENT, false);

        verify(monitoring).applyPending(2L);
    }

    @Test
    void 실패를_기록하지_못하면_그_학생_처리를_멈춘다() {
        MonitoringService monitoring = mock(MonitoringService.class);
        when(frames.findPendingQueue(eq(STUDENT), any()))
                .thenReturn(List.of(new PendingFrameRef(1L, null), new PendingFrameRef(2L, null)));
        doThrow(new CannotAcquireLockException("lock")).when(monitoring).applyPending(1L);
        when(monitoring.recordFailure(anyLong(), any(), any(), any(), anyBoolean()))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        dispatcher(monitoring).drain(STUDENT, false);

        verify(monitoring, never()).applyPending(2L);
    }
}
