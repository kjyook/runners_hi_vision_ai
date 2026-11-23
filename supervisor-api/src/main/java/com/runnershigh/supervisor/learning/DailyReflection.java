package com.runnershigh.supervisor.learning;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/** 하루 만족도(1~5)·메모. 학생 본인만 본다(SPEC-017). */
@Entity
@Table(name = "nav_daily_reflections")
@IdClass(DailyReflection.Key.class)
public class DailyReflection {

    @Id
    @Column(name = "student_id")
    private Long studentId;

    @Id
    @Column(name = "study_date")
    private LocalDate studyDate;

    @Column
    private Integer satisfaction;

    @Column(length = 1000)
    private String memo;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected DailyReflection() {
    }

    public DailyReflection(Long studentId, LocalDate studyDate) {
        this.studentId = studentId;
        this.studyDate = studyDate;
    }

    public void write(Integer satisfaction, String memo, Instant now) {
        this.satisfaction = satisfaction;
        this.memo = memo;
        this.updatedAt = now;
    }

    public Long getStudentId() {
        return studentId;
    }

    public LocalDate getStudyDate() {
        return studyDate;
    }

    public Integer getSatisfaction() {
        return satisfaction;
    }

    public String getMemo() {
        return memo;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public static class Key implements Serializable {
        private Long studentId;
        private LocalDate studyDate;

        public Key() {
        }

        public Key(Long studentId, LocalDate studyDate) {
            this.studentId = studentId;
            this.studyDate = studyDate;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && Objects.equals(studentId, k.studentId) && Objects.equals(studyDate, k.studyDate);
        }

        @Override
        public int hashCode() {
            return Objects.hash(studentId, studyDate);
        }
    }
}
