package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.MonitoringSnapshot;
import com.runnershigh.supervisor.monitoring.engine.MonitoringStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 학생별 현재 판정 상태(학생당 1행, 현재 세션 기준). */
@Entity
@Table(name = "student_monitoring_states")
public class StudentMonitoringState {

    @Id
    @Column(name = "student_id")
    private Long studentId;

    @Column(name = "session_id", nullable = false)
    private String sessionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private MonitoringStatus status;

    @Enumerated(EnumType.STRING)
    private Behavior reason;

    @Column(name = "state_changed_at")
    private Instant stateChangedAt;

    @Column(name = "last_frame_at")
    private Instant lastFrameAt;

    @Column(name = "last_valid_frame_at")
    private Instant lastValidFrameAt;

    @Column(name = "last_received_at")
    private Instant lastReceivedAt;

    @Column(name = "last_frame_id")
    private String lastFrameId;

    @Column(name = "open_event_id")
    private Long openEventId;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected StudentMonitoringState() {
    }

    public StudentMonitoringState(Long studentId, String sessionId, Instant now) {
        this.studentId = studentId;
        this.sessionId = sessionId;
        this.status = MonitoringStatus.FOCUSED;
        this.updatedAt = now;
    }

    public void applySnapshot(MonitoringSnapshot s, String frameId, Instant now) {
        this.status = s.status();
        this.reason = s.reason();
        this.stateChangedAt = s.statusChangedAt();
        this.lastFrameAt = s.lastCapturedAt();
        this.lastValidFrameAt = s.lastValidCapturedAt();
        this.lastReceivedAt = s.lastReceivedAt();
        if (frameId != null) {
            this.lastFrameId = frameId;
        }
        this.updatedAt = now;
    }

    public void switchSession(String nextSessionId) {
        this.sessionId = nextSessionId;
        this.lastFrameId = null;
    }

    public Long getStudentId() {
        return studentId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public MonitoringStatus getStatus() {
        return status;
    }

    public Behavior getReason() {
        return reason;
    }

    public Instant getStateChangedAt() {
        return stateChangedAt;
    }

    public Instant getLastFrameAt() {
        return lastFrameAt;
    }

    public Instant getLastValidFrameAt() {
        return lastValidFrameAt;
    }

    public Instant getLastReceivedAt() {
        return lastReceivedAt;
    }

    public Long getOpenEventId() {
        return openEventId;
    }

    public void setOpenEventId(Long openEventId) {
        this.openEventId = openEventId;
    }
}
