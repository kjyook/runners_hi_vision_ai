package com.runnershigh.supervisor.realtime;

import com.runnershigh.supervisor.alert.AlertService;
import com.runnershigh.supervisor.alert.AlertView;
import com.runnershigh.supervisor.monitoring.MonitoringEvents;
import com.runnershigh.supervisor.supervisor.SupervisorQueryService;
import com.runnershigh.supervisor.supervisor.SupervisorViews.StudentStatusView;
import java.time.Clock;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * DB 커밋이 끝난 뒤에만 실시간 메시지를 보낸다(롤백된 상태를 보내지 않음).
 * 메시지는 보조 수단이며, 프론트는 접속·재접속 시 HTTP 로 최신 상태를 다시 받는다.
 */
@Component
public class RealtimePublisher {

    private static final Logger log = LoggerFactory.getLogger(RealtimePublisher.class);

    private final SimpMessagingTemplate template;
    private final SupervisorQueryService query;
    private final AlertService alerts;
    private final Clock clock;

    public RealtimePublisher(SimpMessagingTemplate template, SupervisorQueryService query, AlertService alerts, Clock clock) {
        this.template = template;
        this.query = query;
        this.alerts = alerts;
        this.clock = clock;
    }

    public static String studentsTopic(long institutionId) {
        return "/topic/institutions/" + institutionId + "/students";
    }

    public static String alertsTopic(long institutionId) {
        return "/topic/institutions/" + institutionId + "/alerts";
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public void onStudentStatus(MonitoringEvents.StudentStatusChanged e) {
        try {
            StudentStatusView view = query.statusView(e.institutionId(), e.studentId());
            template.convertAndSend(studentsTopic(e.institutionId()),
                    new RealtimeMessages.StudentStatusMessage("STUDENT_STATUS", UUID.randomUUID().toString(), clock.instant(), view));
        } catch (RuntimeException ex) {
            log.warn("학생 상태 전송 실패: studentId={}", e.studentId(), ex);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public void onAlertRaised(MonitoringEvents.AlertRaised e) {
        sendAlert("ALERT_RAISED", e.alertId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public void onAlertAcknowledged(MonitoringEvents.AlertAcknowledged e) {
        sendAlert("ALERT_ACKNOWLEDGED", e.alertId());
    }

    private void sendAlert(String type, long alertId) {
        try {
            AlertView view = alerts.view(alertId);
            long institutionId = query.institutionOfStudent(view.studentId());
            template.convertAndSend(alertsTopic(institutionId),
                    new RealtimeMessages.AlertMessage(type, UUID.randomUUID().toString(), view));
        } catch (RuntimeException ex) {
            log.warn("알림 전송 실패: alertId={}", alertId, ex);
        }
    }
}
