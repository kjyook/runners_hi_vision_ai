package com.runnershigh.supervisor.alert;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.monitoring.NonFocusEventRepository;
import com.runnershigh.supervisor.monitoring.MonitoringEvents;
import com.runnershigh.supervisor.monitoring.NonFocusEvent;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AlertService {

    public enum StatusFilter { OPEN, ACKNOWLEDGED, ALL }

    /**
     * SPEC-003 v3: 알림은 비몰입 이벤트 행 그 자체다(알림 ID = 이벤트 ID). 따로 저장하지 않고
     * 이벤트의 확인 시각·근거 이미지 컬럼으로 알림 화면을 만든다. 발생 시각은 비몰입 확정 시각(confirmed_at)이다.
     */
    private final NonFocusEventRepository events;
    private final StudentRepository students;
    private final ApplicationEventPublisher publisher;
    private final Clock clock;

    public AlertService(NonFocusEventRepository events, StudentRepository students,
                        ApplicationEventPublisher publisher, Clock clock) {
        this.events = events;
        this.students = students;
        this.publisher = publisher;
        this.clock = clock;
    }

    /** 비몰입 이벤트 1건 = 알림 1건. 저장된 이벤트에 대해 실시간 알림만 보낸다. */
    public void raise(NonFocusEvent event) {
        publisher.publishEvent(new MonitoringEvents.AlertRaised(event.getId()));
    }

    @Transactional(readOnly = true)
    public List<AlertView> list(AuthPrincipal p, StatusFilter filter, int limit) {
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        List<NonFocusEvent> rows = switch (filter) {
            case OPEN -> events.findByInstitutionIdAndAcknowledgedAtIsNullOrderByConfirmedAtDesc(p.institutionId(), page);
            case ACKNOWLEDGED -> events.findByInstitutionIdAndAcknowledgedAtIsNotNullOrderByConfirmedAtDesc(p.institutionId(), page);
            case ALL -> events.findByInstitutionIdOrderByConfirmedAtDesc(p.institutionId(), page);
        };
        return toViews(rows);
    }

    @Transactional
    public AlertView acknowledge(AuthPrincipal p, long alertId) {
        NonFocusEvent event = events.findByIdAndInstitutionId(alertId, p.institutionId())
                .orElseThrow(() -> ApiException.notFound("알림"));
        if (event.acknowledge(p.supervisorId(), clock.instant())) {
            publisher.publishEvent(new MonitoringEvents.AlertAcknowledged(event.getId()));
        }
        return toViews(List.of(event)).get(0);
    }

    @Transactional(readOnly = true)
    public AlertView view(long alertId) {
        return events.findById(alertId).map(e -> toViews(List.of(e)).get(0))
                .orElseThrow(() -> ApiException.notFound("알림"));
    }

    private List<AlertView> toViews(Collection<NonFocusEvent> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, Student> studentById = students.findAllById(rows.stream().map(NonFocusEvent::getStudentId).toList())
                .stream().collect(Collectors.toMap(Student::getId, Function.identity()));
        return rows.stream().map(e -> {
            Student s = studentById.get(e.getStudentId());
            return new AlertView(e.getId(), e.getId(), e.getStudentId(),
                    s == null ? null : s.getName(), s == null ? null : s.getSeatLabel(),
                    e.getSessionId(), e.getReason(), AlertMessages.of(e.getReason()), e.getConfirmedAt(),
                    List.copyOf(e.evidenceRefs().values()),
                    e.getAcknowledgedAt() != null, e.getAcknowledgedAt());
        }).toList();
    }
}
