package com.runnershigh.supervisor.monitoring;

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

/** 비몰입 구간 1회(진입~해제). 진입 시 알림 1건이 연결된다. */
@Entity
@Table(name = "non_focus_events")
public class NonFocusEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "institution_id", nullable = false)
    private Long institutionId;

    @Column(name = "session_id", nullable = false)
    private String sessionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Behavior reason;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "confirmed_at", nullable = false)
    private Instant confirmedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Column(name = "end_status")
    private String endStatus;

    protected NonFocusEvent() {
    }

    public NonFocusEvent(Long studentId, Long institutionId, String sessionId, Behavior reason,
                         Instant startedAt, Instant confirmedAt) {
        this.studentId = studentId;
        this.institutionId = institutionId;
        this.sessionId = sessionId;
        this.reason = reason;
        this.startedAt = startedAt;
        this.confirmedAt = confirmedAt;
    }

    public void end(Instant at, String status) {
        if (endedAt == null) {
            this.endedAt = at;
            this.endStatus = status;
        }
    }

    public Long getId() {
        return id;
    }

    public Long getStudentId() {
        return studentId;
    }

    public Long getInstitutionId() {
        return institutionId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public Behavior getReason() {
        return reason;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getConfirmedAt() {
        return confirmedAt;
    }

    public Instant getEndedAt() {
        return endedAt;
    }
}
