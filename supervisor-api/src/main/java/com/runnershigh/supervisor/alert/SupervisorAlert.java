package com.runnershigh.supervisor.alert;

import com.runnershigh.supervisor.monitoring.engine.Behavior;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 비몰입 진입 시 1회 생성되는 감독관 알림. 자동 제재 없이 확인 처리만 지원한다. */
@Entity
@Table(name = "supervisor_alerts")
public class SupervisorAlert {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false)
    private Long eventId;

    @Column(name = "institution_id", nullable = false)
    private Long institutionId;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "session_id", nullable = false)
    private String sessionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Behavior reason;

    @Column(nullable = false)
    private String message;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "acknowledged_at")
    private Instant acknowledgedAt;

    @Column(name = "acknowledged_by")
    private Long acknowledgedBy;

    protected SupervisorAlert() {
    }

    public SupervisorAlert(Long eventId, Long institutionId, Long studentId, String sessionId, Behavior reason,
                           String message, Instant createdAt) {
        this.eventId = eventId;
        this.institutionId = institutionId;
        this.studentId = studentId;
        this.sessionId = sessionId;
        this.reason = reason;
        this.message = message;
        this.createdAt = createdAt;
    }

    /** @return 이번 호출로 처음 확인 처리되었으면 true */
    public boolean acknowledge(Long supervisorId, Instant at) {
        if (acknowledgedAt != null) {
            return false;
        }
        this.acknowledgedAt = at;
        this.acknowledgedBy = supervisorId;
        return true;
    }

    public Long getId() {
        return id;
    }

    public Long getEventId() {
        return eventId;
    }

    public Long getInstitutionId() {
        return institutionId;
    }

    public Long getStudentId() {
        return studentId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public Behavior getReason() {
        return reason;
    }

    public String getMessage() {
        return message;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getAcknowledgedAt() {
        return acknowledgedAt;
    }
}
