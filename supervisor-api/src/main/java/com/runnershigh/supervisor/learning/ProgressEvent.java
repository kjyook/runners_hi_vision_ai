package com.runnershigh.supervisor.learning;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 학생이 확인한 진도(누적 완료 수량) 기록. 이력은 고치지 않고 쌓는다(SPEC-017). */
@Entity
@Table(name = "nav_progress_events")
public class ProgressEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "plan_id", nullable = false)
    private Long planId;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "completed_amount", nullable = false)
    private int completedAmount;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;

    @Column(name = "request_id", length = 64)
    private String requestId;

    protected ProgressEvent() {
    }

    public ProgressEvent(Long planId, Long studentId, int completedAmount, Instant recordedAt, String requestId) {
        this.planId = planId;
        this.studentId = studentId;
        this.completedAmount = completedAmount;
        this.recordedAt = recordedAt;
        this.requestId = requestId;
    }

    public Long getId() {
        return id;
    }

    public Long getPlanId() {
        return planId;
    }

    public Long getStudentId() {
        return studentId;
    }

    public int getCompletedAmount() {
        return completedAmount;
    }

    public Instant getRecordedAt() {
        return recordedAt;
    }

    public String getRequestId() {
        return requestId;
    }
}
