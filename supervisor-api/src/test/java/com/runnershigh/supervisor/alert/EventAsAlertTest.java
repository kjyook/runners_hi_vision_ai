package com.runnershigh.supervisor.alert;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.PrincipalType;
import com.runnershigh.supervisor.monitoring.MonitoringEvents;
import com.runnershigh.supervisor.monitoring.NonFocusEvent;
import com.runnershigh.supervisor.monitoring.NonFocusEventRepository;
import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import com.runnershigh.supervisor.student.StudentRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

/** SPEC-003 v3: 알림은 비몰입 이벤트 행 그 자체다(알림 ID = 이벤트 ID, 근거 이미지는 이벤트 컬럼). */
class EventAsAlertTest {

    static final Instant NOW = Instant.parse("2026-11-10T05:00:00Z");

    @Test
    void 근거_이미지는_시작_중간_확정_순서로_있는_것만() {
        NonFocusEvent e = new NonFocusEvent(102L, 1L, "s", Behavior.PHONE_USAGE, NOW.minusSeconds(180), NOW);
        e.setEvidence(EvidenceType.CONFIRMATION, "img_c");
        e.setEvidence(EvidenceType.START, "img_s");
        assertEquals(List.of(EvidenceType.START, EvidenceType.CONFIRMATION), List.copyOf(e.evidenceRefs().keySet()));
        assertEquals(List.of("img_s", "img_c"), List.copyOf(e.evidenceRefs().values()));
        assertNull(e.evidenceRef(EvidenceType.MIDDLE));
    }

    @Test
    void 알림_보기와_확인은_이벤트로_처리하고_확인은_한_번만_알린다() {
        NonFocusEventRepository events = mock(NonFocusEventRepository.class);
        StudentRepository students = mock(StudentRepository.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        AlertService service = new AlertService(events, students, publisher, Clock.fixed(NOW, ZoneOffset.UTC));

        NonFocusEvent real = new NonFocusEvent(102L, 1L, "s-102", Behavior.PHONE_USAGE, NOW.minusSeconds(180), NOW);
        real.setEvidence(EvidenceType.START, "img_s");
        org.springframework.test.util.ReflectionTestUtils.setField(real, "id", 7L); // 저장된 이벤트 흉내
        when(events.findByIdAndInstitutionId(7L, 1L)).thenReturn(Optional.of(real));
        when(students.findAllById(any())).thenReturn(List.of());

        AuthPrincipal supervisor = new AuthPrincipal(PrincipalType.SUPERVISOR, 1, null, 3L);
        AlertView first = service.acknowledge(supervisor, 7L);
        assertTrue(first.acknowledged());
        assertEquals(NOW, first.acknowledgedAt());
        assertEquals(3L, real.getAcknowledgedBy());
        assertEquals(List.of("img_s"), first.evidenceImageRefs());
        assertEquals(AlertMessages.of(Behavior.PHONE_USAGE), first.message());
        assertEquals(NOW, first.occurredAt(), "발생 시각 = 비몰입 확정 시각");

        AlertView again = service.acknowledge(supervisor, 7L);
        assertTrue(again.acknowledged());
        verify(publisher, times(1)).publishEvent(any(MonitoringEvents.AlertAcknowledged.class));
    }
}
