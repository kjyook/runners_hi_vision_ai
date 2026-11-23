package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.LearningEnums.PlanStatus;
import com.runnershigh.supervisor.learning.LearningEnums.PlanUnit;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;

/** 학습 계획(목표). 학생 본인만 읽고 쓴다(SPEC-016). */
@Entity
@Table(name = "nav_study_plans")
public class StudyPlan {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "subject_id")
    private Long subjectId;

    @Column(nullable = false, length = 100)
    private String title;

    @Column(name = "plan_date", nullable = false)
    private LocalDate planDate;

    @Column(name = "target_amount")
    private Integer targetAmount;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private PlanUnit unit;

    @Column
    private Integer difficulty;

    @Column(name = "expected_minutes")
    private Integer expectedMinutes;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PlanStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    protected StudyPlan() {
    }

    public StudyPlan(Long studentId, Long subjectId, String title, LocalDate planDate, Integer targetAmount, PlanUnit unit,
                     Integer difficulty, Integer expectedMinutes, Instant now) {
        this.studentId = studentId;
        this.subjectId = subjectId;
        this.title = title;
        this.planDate = planDate;
        this.targetAmount = targetAmount;
        this.unit = unit;
        this.difficulty = difficulty;
        this.expectedMinutes = expectedMinutes;
        this.status = PlanStatus.PLANNED;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void changeStatus(PlanStatus next, Instant now) {
        if (status == next) {
            return;
        }
        status = next;
        completedAt = next == PlanStatus.DONE ? now : null;
        updatedAt = now;
    }

    public void update(Long subjectId, String title, LocalDate planDate, Integer targetAmount, PlanUnit unit,
                       Integer difficulty, Integer expectedMinutes, Instant now) {
        if (subjectId != null) {
            this.subjectId = subjectId;
        }
        if (title != null) {
            this.title = title;
        }
        if (planDate != null) {
            this.planDate = planDate;
        }
        if (targetAmount != null) {
            this.targetAmount = targetAmount;
        }
        if (unit != null) {
            this.unit = unit;
        }
        if (difficulty != null) {
            this.difficulty = difficulty;
        }
        if (expectedMinutes != null) {
            this.expectedMinutes = expectedMinutes;
        }
        this.updatedAt = now;
    }

    public void delete(Instant now) {
        deletedAt = now;
        updatedAt = now;
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }

    public Long getId() {
        return id;
    }

    public Long getStudentId() {
        return studentId;
    }

    public Long getSubjectId() {
        return subjectId;
    }

    public String getTitle() {
        return title;
    }

    public LocalDate getPlanDate() {
        return planDate;
    }

    public Integer getTargetAmount() {
        return targetAmount;
    }

    public PlanUnit getUnit() {
        return unit;
    }

    public Integer getDifficulty() {
        return difficulty;
    }

    public Integer getExpectedMinutes() {
        return expectedMinutes;
    }

    public PlanStatus getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }
}
