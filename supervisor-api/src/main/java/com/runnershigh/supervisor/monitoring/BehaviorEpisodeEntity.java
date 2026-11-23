package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.EpisodeEndReason;
import com.runnershigh.supervisor.monitoring.engine.EpisodeState;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "behavior_episodes")
public class BehaviorEpisodeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "session_id", nullable = false)
    private String sessionId;

    @Enumerated(EnumType.STRING)
    @Column(name = "behavior_type", nullable = false)
    private Behavior behaviorType;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "start_frame_id", nullable = false)
    private String startFrameId;

    @Column(name = "start_image_ref", length = 64)
    private String startImageRef;

    @Column(name = "last_seen_at", nullable = false)
    private Instant lastSeenAt;

    /** 이 행동을 마지막으로 판단(감지·미검출)한 캡처 시각. 판단 보류 프레임은 바꾸지 않는다(V3 이전 행은 null). */
    @Column(name = "last_observed_at")
    private Instant lastObservedAt;

    @Column(name = "miss_streak", nullable = false)
    private int missStreak;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @Column(name = "confirm_frame_id")
    private String confirmFrameId;

    @Column(name = "confirm_image_ref", length = 64)
    private String confirmImageRef;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "end_reason")
    private EpisodeEndReason endReason;

    protected BehaviorEpisodeEntity() {
    }

    public BehaviorEpisodeEntity(Long studentId, String sessionId, EpisodeState ep) {
        this.studentId = studentId;
        this.sessionId = sessionId;
        this.behaviorType = ep.behavior();
        this.startedAt = ep.startedAt();
        this.startFrameId = ep.startFrameId();
        this.startImageRef = ep.startImageRef();
        update(ep);
    }

    public void update(EpisodeState ep) {
        this.lastSeenAt = ep.lastSeenAt();
        this.lastObservedAt = ep.lastObservedAt();
        this.missStreak = ep.missStreak();
        this.confirmedAt = ep.confirmedAt();
        this.confirmFrameId = ep.confirmFrameId();
        this.confirmImageRef = ep.confirmImageRef();
    }

    public void close(EpisodeState last, Instant at, EpisodeEndReason reason) {
        update(last);
        this.endedAt = at;
        this.endReason = reason;
    }

    public EpisodeState toState() {
        return new EpisodeState(behaviorType, startedAt, startFrameId, startImageRef, lastSeenAt, missStreak,
                confirmedAt, confirmFrameId, confirmImageRef, lastObservedAt);
    }

    public Long getStudentId() {
        return studentId;
    }

    public Behavior getBehaviorType() {
        return behaviorType;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getLastSeenAt() {
        return lastSeenAt;
    }
}
