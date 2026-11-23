package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import java.util.EnumMap;
import java.util.Map;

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

/**
 * 비몰입 구간 1회(진입~해제). 이 행 자체가 감독관 알림 1건이다(SPEC-014 v3: 알림·근거 이미지 테이블을 합침).
 * 알림 ID = 이벤트 ID. 근거 이미지는 최초 감지·중간·확정 시점의 이미지 참조값 3개 컬럼에 둔다.
 */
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

    /** 비몰입(NON_FOCUSED) 또는 상태 확인 필요(CHECK_NEEDED) — SPEC-015 */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private EventKind kind = EventKind.NON_FOCUSED;

    /** 감독관에게 알림으로 띄웠는지. 같은 학생·종류가 쿨다운(10분) 안에 다시 생기면 false(이벤트 기록만 남음) */
    @Column(nullable = false)
    private boolean notified = true;

    /** 비몰입 사유. 상태 확인 필요(CHECK_NEEDED) 이벤트는 null */
    @Enumerated(EnumType.STRING)
    private Behavior reason;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "confirmed_at", nullable = false)
    private Instant confirmedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    /** 종료 직후 판정 상태(FOCUSED·SUSPECTED·CHECK_REQUIRED) 또는 SESSION_RESET */
    @Column(name = "end_status", length = 20)
    private String endStatus;

    @Column(name = "start_image_ref", length = 64)
    private String startImageRef;

    @Column(name = "middle_image_ref", length = 64)
    private String middleImageRef;

    @Column(name = "confirm_image_ref", length = 64)
    private String confirmImageRef;

    /** 감독관 알림 확인 시각·확인한 감독관 ID(미확인이면 null) */
    @Column(name = "acknowledged_at")
    private Instant acknowledgedAt;

    @Column(name = "acknowledged_by")
    private Long acknowledgedBy;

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

    /** 카메라·연결 문제로 상태 확인 필요(CHECK_REQUIRED)에 들어간 이벤트 */
    public static NonFocusEvent checkNeeded(Long studentId, Long institutionId, String sessionId, Instant at) {
        NonFocusEvent e = new NonFocusEvent(studentId, institutionId, sessionId, null, at, at);
        e.kind = EventKind.CHECK_NEEDED;
        return e;
    }

    public EventKind getKind() {
        return kind;
    }

    public boolean isNotified() {
        return notified;
    }

    /** 쿨다운으로 알림을 띄우지 않을 때 */
    public void suppressNotification() {
        this.notified = false;
    }

    public void end(Instant at, String status) {
        if (endedAt == null) {
            this.endedAt = at;
            this.endStatus = status;
        }
    }

    /** 근거 이미지 참조값 저장(소유 확인된 서버 저장 이미지만 넘긴다) */
    public void setEvidence(EvidenceType type, String imageRef) {
        switch (type) {
            case START -> this.startImageRef = imageRef;
            case MIDDLE -> this.middleImageRef = imageRef;
            case CONFIRMATION -> this.confirmImageRef = imageRef;
        }
    }

    public String evidenceRef(EvidenceType type) {
        return switch (type) {
            case START -> startImageRef;
            case MIDDLE -> middleImageRef;
            case CONFIRMATION -> confirmImageRef;
        };
    }

    /** 있는 근거 이미지만 START → MIDDLE → CONFIRMATION 순서로 */
    public Map<EvidenceType, String> evidenceRefs() {
        Map<EvidenceType, String> refs = new EnumMap<>(EvidenceType.class);
        for (EvidenceType t : EvidenceType.values()) {
            String ref = evidenceRef(t);
            if (ref != null) {
                refs.put(t, ref);
            }
        }
        return refs;
    }

    /** 알림 확인. 이미 확인됐으면 false */
    public boolean acknowledge(Long supervisorId, Instant at) {
        if (acknowledgedAt != null) {
            return false;
        }
        this.acknowledgedAt = at;
        this.acknowledgedBy = supervisorId;
        return true;
    }

    public Instant getAcknowledgedAt() {
        return acknowledgedAt;
    }

    public Long getAcknowledgedBy() {
        return acknowledgedBy;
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
