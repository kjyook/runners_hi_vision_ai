package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.LearningEnums.SessionEndReason;
import com.runnershigh.supervisor.learning.LearningEnums.SessionType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * 학습 세션(공부한 구간). 카메라 세션(monitoring_sessions.session_id)과는 monitoringSessionId 로 정확히 연결한다(SPEC-005).
 * 한 학생에게 진행 중(ended_at 없음) 세션은 하나만 둔다.
 */
@Entity
@Table(name = "nav_study_sessions")
public class StudySession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "plan_id")
    private Long planId;

    @Column(name = "subject_id")
    private Long subjectId;

    @Enumerated(EnumType.STRING)
    @Column(name = "session_type", nullable = false, length = 20)
    private SessionType sessionType;

    @Column(name = "monitoring_session_id", length = 100)
    private String monitoringSessionId;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "end_reason", length = 20)
    private SessionEndReason endReason;

    @Column(name = "request_id", length = 64)
    private String requestId;

    protected StudySession() {
    }

    public StudySession(Long studentId, Long planId, Long subjectId, SessionType sessionType, String monitoringSessionId,
                        Instant startedAt, String requestId) {
        this.studentId = studentId;
        this.planId = planId;
        this.subjectId = subjectId;
        this.sessionType = sessionType;
        this.monitoringSessionId = monitoringSessionId;
        this.startedAt = startedAt;
        this.requestId = requestId;
    }

    public void finish(Instant at, SessionEndReason reason) {
        if (endedAt == null) {
            endedAt = at.isBefore(startedAt) ? startedAt : at;
            endReason = reason;
        }
    }

    public boolean isOpen() {
        return endedAt == null;
    }

    public Long getId() {
        return id;
    }

    public Long getStudentId() {
        return studentId;
    }

    public Long getPlanId() {
        return planId;
    }

    public Long getSubjectId() {
        return subjectId;
    }

    public SessionType getSessionType() {
        return sessionType;
    }

    public String getMonitoringSessionId() {
        return monitoringSessionId;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getEndedAt() {
        return endedAt;
    }

    public SessionEndReason getEndReason() {
        return endReason;
    }

    public String getRequestId() {
        return requestId;
    }
}
