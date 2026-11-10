package com.runnershigh.supervisor.alert;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.monitoring.EventEvidenceImage;
import com.runnershigh.supervisor.monitoring.EventEvidenceImageRepository;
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

    private final SupervisorAlertRepository alerts;
    private final EventEvidenceImageRepository evidence;
    private final StudentRepository students;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public AlertService(SupervisorAlertRepository alerts, EventEvidenceImageRepository evidence,
                        StudentRepository students, ApplicationEventPublisher events, Clock clock) {
        this.alerts = alerts;
        this.evidence = evidence;
        this.students = students;
        this.events = events;
        this.clock = clock;
    }

    /** 비몰입 이벤트당 1건. 같은 이벤트로 다시 호출되어도 새로 만들지 않는다. */
    @Transactional
    public SupervisorAlert raise(NonFocusEvent event) {
        return alerts.findByEventId(event.getId()).orElseGet(() -> {
            SupervisorAlert alert = alerts.save(new SupervisorAlert(event.getId(), event.getInstitutionId(),
                    event.getStudentId(), event.getSessionId(), event.getReason(),
                    AlertMessages.of(event.getReason()), clock.instant()));
            events.publishEvent(new MonitoringEvents.AlertRaised(alert.getId()));
            return alert;
        });
    }

    @Transactional(readOnly = true)
    public List<AlertView> list(AuthPrincipal p, StatusFilter filter, int limit) {
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        List<SupervisorAlert> rows = switch (filter) {
            case OPEN -> alerts.findByInstitutionIdAndAcknowledgedAtIsNullOrderByCreatedAtDesc(p.institutionId(), page);
            case ACKNOWLEDGED -> alerts.findByInstitutionIdAndAcknowledgedAtIsNotNullOrderByCreatedAtDesc(p.institutionId(), page);
            case ALL -> alerts.findByInstitutionIdOrderByCreatedAtDesc(p.institutionId(), page);
        };
        return toViews(rows);
    }

    @Transactional
    public AlertView acknowledge(AuthPrincipal p, long alertId) {
        SupervisorAlert alert = alerts.findByIdAndInstitutionId(alertId, p.institutionId())
                .orElseThrow(() -> ApiException.notFound("알림"));
        if (alert.acknowledge(p.supervisorId(), clock.instant())) {
            events.publishEvent(new MonitoringEvents.AlertAcknowledged(alert.getId()));
        }
        return toViews(List.of(alert)).get(0);
    }

    @Transactional(readOnly = true)
    public AlertView view(long alertId) {
        return alerts.findById(alertId).map(a -> toViews(List.of(a)).get(0))
                .orElseThrow(() -> ApiException.notFound("알림"));
    }

    private List<AlertView> toViews(Collection<SupervisorAlert> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, Student> studentById = students.findAllById(rows.stream().map(SupervisorAlert::getStudentId).toList())
                .stream().collect(Collectors.toMap(Student::getId, Function.identity()));
        Map<Long, List<String>> refsByEvent = evidence.findByEventIdIn(rows.stream().map(SupervisorAlert::getEventId).toList())
                .stream()
                .sorted((a, b) -> a.getSelectionType().compareTo(b.getSelectionType()))
                .collect(Collectors.groupingBy(EventEvidenceImage::getEventId,
                        Collectors.mapping(EventEvidenceImage::getImageRef, Collectors.toList())));
        return rows.stream().map(a -> {
            Student s = studentById.get(a.getStudentId());
            return new AlertView(a.getId(), a.getEventId(), a.getStudentId(),
                    s == null ? null : s.getName(), s == null ? null : s.getSeatLabel(),
                    a.getSessionId(), a.getReason(), a.getMessage(), a.getCreatedAt(),
                    refsByEvent.getOrDefault(a.getEventId(), List.of()),
                    a.getAcknowledgedAt() != null, a.getAcknowledgedAt());
        }).toList();
    }
}
