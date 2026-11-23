package com.runnershigh.supervisor.vision;

import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.Observation;
import com.runnershigh.supervisor.monitoring.engine.FrameStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 수신한 프레임 결과. 카테고리 값(YES/NO/UNKNOWN)·신뢰값과 이미지 참조값을 보관한다(원본은 ImageStore). */
@Entity
@Table(name = "vision_frames")
public class VisionFrame {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "frame_id", nullable = false)
    private String frameId;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "session_id", nullable = false)
    private String sessionId;

    @Column(name = "captured_at", nullable = false)
    private Instant capturedAt;

    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "frame_status", nullable = false)
    private FrameStatus frameStatus;

    @Enumerated(EnumType.STRING)
    private Observation presence;

    @Enumerated(EnumType.STRING)
    @Column(name = "lying_down")
    private Observation lyingDown;

    @Enumerated(EnumType.STRING)
    @Column(name = "phone_usage")
    private Observation phoneUsage;

    @Enumerated(EnumType.STRING)
    @Column(name = "head_down")
    private Observation headDown;

    @Enumerated(EnumType.STRING)
    @Column(name = "hand_visible")
    private Observation handVisible;

    /** 카테고리별 신뢰값(0~1). 저장·표시만 하고 판정에는 쓰지 않는다(SPEC-014 v2). */
    @Column(name = "presence_confidence")
    private Double presenceConfidence;

    @Column(name = "lying_down_confidence")
    private Double lyingDownConfidence;

    @Column(name = "phone_usage_confidence")
    private Double phoneUsageConfidence;

    @Column(name = "head_down_confidence")
    private Double headDownConfidence;

    @Column(name = "hand_visible_confidence")
    private Double handVisibleConfidence;

    @Column(name = "image_ref", length = 64)
    private String imageRef;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private FrameOutcome outcome;

    @Column(name = "processed_at")
    private Instant processedAt;

    /** 판정 시도 횟수(일시적 오류로 다시 시도한 횟수 포함) */
    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    /** 일시적 오류 뒤 다시 시도할 수 있는 시각. 그 전에는 이 학생의 뒤 프레임도 기다린다(순서 유지). */
    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    /** 마지막 실패 분류와 예외 종류(예: "TRANSIENT:CannotAcquireLockException"). 메시지·개인정보는 넣지 않는다. */
    @Column(name = "last_error", length = 255)
    private String lastError;

    protected VisionFrame() {
    }

    public VisionFrame(String frameId, Long studentId, String sessionId, Instant capturedAt, Instant receivedAt,
                       FrameStatus frameStatus, Categories categories, String imageRef, FrameOutcome outcome) {
        this(frameId, studentId, sessionId, capturedAt, receivedAt, frameStatus, categories, null, imageRef, outcome);
    }

    public VisionFrame(String frameId, Long studentId, String sessionId, Instant capturedAt, Instant receivedAt,
                       FrameStatus frameStatus, Categories categories, CategoryConfidences confidences,
                       String imageRef, FrameOutcome outcome) {
        this.frameId = frameId;
        this.studentId = studentId;
        this.sessionId = sessionId;
        this.capturedAt = capturedAt;
        this.receivedAt = receivedAt;
        this.frameStatus = frameStatus;
        if (categories != null) {
            this.presence = categories.presence();
            this.lyingDown = categories.lyingDown();
            this.phoneUsage = categories.phoneUsage();
            this.headDown = categories.headDown();
            this.handVisible = categories.handVisible();
        }
        if (categories != null && confidences != null) {
            this.presenceConfidence = confidences.presence();
            this.lyingDownConfidence = confidences.lyingDown();
            this.phoneUsageConfidence = confidences.phoneUsage();
            this.headDownConfidence = confidences.headDown();
            this.handVisibleConfidence = confidences.handVisible();
        }
        this.imageRef = imageRef;
        this.outcome = outcome;
    }

    /**
     * 분석된(OK) 프레임의 카테고리. OK 인데 값이 하나라도 비어 있으면 데이터 형식 오류다.
     *
     * @throws InvalidFrameDataException OK 프레임의 카테고리가 불완전할 때
     */
    public Categories categories() {
        if (frameStatus != FrameStatus.OK) {
            return null;
        }
        if (presence == null || lyingDown == null || phoneUsage == null || headDown == null || handVisible == null) {
            throw new InvalidFrameDataException("OK 프레임의 카테고리 값이 비어 있습니다");
        }
        return new Categories(presence, lyingDown, phoneUsage, headDown, handVisible);
    }

    /** 저장된 신뢰값(분석 불가 프레임이면 null) */
    public CategoryConfidences confidences() {
        if (frameStatus != FrameStatus.OK) {
            return null;
        }
        return new CategoryConfidences(presenceConfidence, lyingDownConfidence, phoneUsageConfidence,
                headDownConfidence, handVisibleConfidence);
    }

    public void markProcessed(FrameOutcome result, Instant at) {
        this.outcome = result;
        this.processedAt = at;
        this.nextAttemptAt = null;
    }

    /**
     * 같은 frameId 로 다시 온 요청이 처음 받은 내용과 같은지(이미지 제외). 재전송이면 같아야 한다.
     * 캡처 시각은 DB 가 밀리초까지만 보관하므로 1ms 미만 차이는 같은 값으로 본다. 카테고리 값과 신뢰값도 비교한다.
     */
    public boolean sameContent(Long otherStudentId, String otherSessionId, Instant otherCapturedAt,
                               FrameStatus otherStatus, Categories otherCategories, CategoryConfidences otherConfidences) {
        if (!studentId.equals(otherStudentId) || !sessionId.equals(otherSessionId) || frameStatus != otherStatus) {
            return false;
        }
        if (Math.abs(java.time.Duration.between(capturedAt, otherCapturedAt).toNanos()) >= 1_000_000L) {
            return false;
        }
        if (frameStatus != FrameStatus.OK) {
            return true;
        }
        CategoryConfidences other = otherConfidences == null ? CategoryConfidences.NONE : otherConfidences;
        return otherCategories != null
                && otherCategories.presence() == presence
                && otherCategories.lyingDown() == lyingDown
                && otherCategories.phoneUsage() == phoneUsage
                && otherCategories.headDown() == headDown
                && otherCategories.handVisible() == handVisible
                && java.util.Objects.equals(other.presence(), presenceConfidence)
                && java.util.Objects.equals(other.lyingDown(), lyingDownConfidence)
                && java.util.Objects.equals(other.phoneUsage(), phoneUsageConfidence)
                && java.util.Objects.equals(other.headDown(), headDownConfidence)
                && java.util.Objects.equals(other.handVisible(), handVisibleConfidence);
    }

    /** 일시적 오류: PENDING 을 유지하고 다음 시도 시각을 기록한다. */
    public void scheduleRetry(String error, Instant nextAttempt) {
        this.attemptCount++;
        this.lastError = error;
        this.nextAttemptAt = nextAttempt;
    }

    /** 최종 실패: 판정에 반영하지 않는 FAILED_* 상태로 닫는다. */
    public void markFailed(FrameOutcome failure, String error, Instant at) {
        this.attemptCount++;
        this.lastError = error;
        markProcessed(failure, at);
    }

    public Long getId() {
        return id;
    }

    public String getSessionId() {
        return sessionId;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }

    public String getFrameId() {
        return frameId;
    }

    public Long getStudentId() {
        return studentId;
    }

    public Instant getCapturedAt() {
        return capturedAt;
    }

    public String getImageRef() {
        return imageRef;
    }

    public FrameStatus getFrameStatus() {
        return frameStatus;
    }

    public FrameOutcome getOutcome() {
        return outcome;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public String getLastError() {
        return lastError;
    }
}
