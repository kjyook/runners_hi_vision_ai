package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.LearningEnums.BreakSource;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 학습 세션 안의 휴식 구간. 순공시간 = 세션 시간 − 휴식 시간(SPEC-016). */
@Entity
@Table(name = "nav_study_breaks")
public class StudyBreak {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private BreakSource source;

    protected StudyBreak() {
    }

    public StudyBreak(Long sessionId, Instant startedAt, BreakSource source) {
        this.sessionId = sessionId;
        this.startedAt = startedAt;
        this.source = source;
    }

    public void end(Instant at) {
        if (endedAt == null) {
            endedAt = at.isBefore(startedAt) ? startedAt : at;
        }
    }

    public boolean isOpen() {
        return endedAt == null;
    }

    public Long getId() {
        return id;
    }

    public Long getSessionId() {
        return sessionId;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getEndedAt() {
        return endedAt;
    }

    public BreakSource getSource() {
        return source;
    }
}
