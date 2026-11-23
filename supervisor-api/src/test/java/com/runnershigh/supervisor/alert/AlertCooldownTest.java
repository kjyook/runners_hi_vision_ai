package com.runnershigh.supervisor.alert;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.runnershigh.supervisor.monitoring.EventKind;
import com.runnershigh.supervisor.monitoring.MonitoringEvents;
import com.runnershigh.supervisor.monitoring.NonFocusEvent;
import com.runnershigh.supervisor.monitoring.NonFocusEventRepository;
import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.student.StudentRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

/** SPEC-016 AC-03: 같은 학생·같은 종류(사유) 알림은 10분 안에 다시 띄우지 않는다(이벤트 기록은 남음). */
class AlertCooldownTest {

    static final Instant NOW = Instant.parse("2026-11-22T05:00:00Z");

    NonFocusEventRepository events = mock(NonFocusEventRepository.class);
    ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    AlertService service = new AlertService(events, mock(StudentRepository.class), publisher, Clock.fixed(NOW, ZoneOffset.UTC));

    private static NonFocusEvent event(long id, Behavior reason, Instant at) {
        NonFocusEvent e = new NonFocusEvent(102L, 1L, "s", reason, at.minusSeconds(180), at);
        ReflectionTestUtils.setField(e, "id", id);
        return e;
    }

    @Test
    void 십분_안의_같은_사유_재발생은_알리지_않는다() {
        NonFocusEvent prev = event(1, Behavior.PHONE_USAGE, NOW.minusSeconds(300));
        NonFocusEvent next = event(2, Behavior.PHONE_USAGE, NOW);
        when(events.findLastNotified(eq(102L), eq(EventKind.NON_FOCUSED), eq(Behavior.PHONE_USAGE), eq(2L), any()))
                .thenReturn(List.of(prev));
        service.raise(next);
        assertFalse(next.isNotified());
        verify(publisher, never()).publishEvent(any(MonitoringEvents.AlertRaised.class));
    }

    @Test
    void 십분이_지났거나_처음이면_알린다() {
        NonFocusEvent prev = event(1, Behavior.PHONE_USAGE, NOW.minusSeconds(601));
        NonFocusEvent next = event(2, Behavior.PHONE_USAGE, NOW);
        when(events.findLastNotified(eq(102L), eq(EventKind.NON_FOCUSED), eq(Behavior.PHONE_USAGE), eq(2L), any()))
                .thenReturn(List.of(prev));
        service.raise(next);
        assertTrue(next.isNotified());

        NonFocusEvent check = NonFocusEvent.checkNeeded(102L, 1L, "s", NOW);
        ReflectionTestUtils.setField(check, "id", 3L);
        when(events.findLastNotified(eq(102L), eq(EventKind.CHECK_NEEDED), isNull(), anyLong(), any())).thenReturn(List.of());
        service.raise(check);
        assertTrue(check.isNotified());
        assertEquals(EventKind.CHECK_NEEDED, check.getKind());
        verify(publisher, times(2)).publishEvent(any(MonitoringEvents.AlertRaised.class));
    }
}
