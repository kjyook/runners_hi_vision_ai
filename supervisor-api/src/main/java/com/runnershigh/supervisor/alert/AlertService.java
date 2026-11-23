package com.runnershigh.supervisor.alert;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.monitoring.NonFocusEventRepository;
import com.runnershigh.supervisor.monitoring.MonitoringEvents;
import com.runnershigh.supervisor.monitoring.NonFocusEvent;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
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
    /** 같은 학생·같은 종류(사유) 알림을 다시 띄우지 않는 시간(SPEC-004, 기본 10분) */
    private Duration cooldown = Duration.ofMinutes(10);

    public AlertService(NonFocusEventRepository events, StudentRepository students,
                        ApplicationEventPublisher publisher, Clock clock) {
        this.events = events;
        this.students = students;
        this.publisher = publisher;
        this.clock = clock;
    }

    @Value("${monitoring.alerts.cooldown:PT10M}")
    void setCooldown(Duration cooldown) {
        this.cooldown = cooldown;
    }

    /**
     * 이벤트 1건 = 알림 1건. 같은 학생·종류·사유로 마지막으로 띄운 알림이 쿨다운 안이면 이벤트는 남기되 알림으로 띄우지 않는다.
     * 자동 제재는 없다(감독관 확인용 안내).
     */
    public void raise(NonFocusEvent event) {
        boolean recent = events.findLastNotified(event.getStudentId(), event.getKind(), event.getReason(), event.getId(),
                        PageRequest.of(0, 1)).stream()
                .anyMatch(prev -> Duration.between(prev.getConfirmedAt(), event.getConfirmedAt()).compareTo(cooldown) < 0);
        if (recent) {
            event.suppressNotification();
            return;
        }
        publisher.publishEvent(new MonitoringEvents.AlertRaised(event.getId()));
    }

    @Transactional(readOnly = true)
    public List<AlertView> list(AuthPrincipal p, StatusFilter filter, int limit) {
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        List<NonFocusEvent> rows = switch (filter) {
            case OPEN -> events.findByInstitutionIdAndNotifiedTrueAndAcknowledgedAtIsNullOrderByConfirmedAtDesc(p.institutionId(), page);
            case ACKNOWLEDGED -> events.findByInstitutionIdAndNotifiedTrueAndAcknowledgedAtIsNotNullOrderByConfirmedAtDesc(p.institutionId(), page);
            case ALL -> events.findByInstitutionIdAndNotifiedTrueOrderByConfirmedAtDesc(p.institutionId(), page);
        };
        return toViews(rows);
    }

    @Transactional
    public AlertView acknowledge(AuthPrincipal p, long alertId) {
        NonFocusEvent event = events.findByIdAndInstitutionId(alertId, p.institutionId())
                .filter(NonFocusEvent::isNotified) // 쿨다운으로 띄우지 않은 이벤트는 알림이 아니다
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
            return new AlertView(e.getId(), e.getId(), e.getKind().name(), e.getStudentId(),
                    s == null ? null : s.getName(), s == null ? null : s.getSeatLabel(),
                    e.getSessionId(), e.getReason(), AlertMessages.of(e.getReason()), e.getConfirmedAt(),
                    List.copyOf(e.evidenceRefs().values()),
                    e.getAcknowledgedAt() != null, e.getAcknowledgedAt());
        }).toList();
    }
}
