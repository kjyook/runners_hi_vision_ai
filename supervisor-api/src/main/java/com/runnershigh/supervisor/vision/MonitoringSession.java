package com.runnershigh.supervisor.vision;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "monitoring_sessions")
public class MonitoringSession {

    @Id
    @Column(name = "session_id")
    private String sessionId;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SessionState state;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "state_changed_at", nullable = false)
    private Instant stateChangedAt;

    @Column(name = "last_frame_at")
    private Instant lastFrameAt;

    protected MonitoringSession() {
    }

    public MonitoringSession(String sessionId, Long studentId, Instant startedAt) {
        this.sessionId = sessionId;
        this.studentId = studentId;
        this.state = SessionState.ACTIVE;
        this.startedAt = startedAt;
        this.stateChangedAt = startedAt;
    }

    public void changeState(SessionState next, Instant at) {
        if (state != next) {
            state = next;
            stateChangedAt = at;
        }
    }

    public void touchFrame(Instant capturedAt) {
        if (lastFrameAt == null || capturedAt.isAfter(lastFrameAt)) {
            lastFrameAt = capturedAt;
        }
    }

    public String getSessionId() {
        return sessionId;
    }

    public Long getStudentId() {
        return studentId;
    }

    public SessionState getState() {
        return state;
    }

    public Instant getStateChangedAt() {
        return stateChangedAt;
    }
}
