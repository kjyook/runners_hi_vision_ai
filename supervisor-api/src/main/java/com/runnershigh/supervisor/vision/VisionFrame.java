package com.runnershigh.supervisor.vision;

import com.runnershigh.supervisor.monitoring.engine.Categories;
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

/** 수신한 프레임 결과. 원본 이미지는 저장하지 않고 기존 시스템의 참조값만 보관한다. */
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

    private Boolean presence;

    @Column(name = "lying_down")
    private Boolean lyingDown;

    @Column(name = "phone_usage")
    private Boolean phoneUsage;

    @Column(name = "head_down")
    private Boolean headDown;

    @Column(name = "hand_visible")
    private Boolean handVisible;

    @Column(name = "image_ref")
    private String imageRef;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private FrameOutcome outcome;

    @Column(name = "processed_at")
    private Instant processedAt;

    protected VisionFrame() {
    }

    public VisionFrame(String frameId, Long studentId, String sessionId, Instant capturedAt, Instant receivedAt,
                       FrameStatus frameStatus, Categories categories, String imageRef, FrameOutcome outcome) {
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
        this.imageRef = imageRef;
        this.outcome = outcome;
    }

    public Categories categories() {
        if (frameStatus != FrameStatus.OK || presence == null) {
            return null;
        }
        return new Categories(presence, lyingDown, phoneUsage, headDown, handVisible);
    }

    public void markProcessed(FrameOutcome result, Instant at) {
        this.outcome = result;
        this.processedAt = at;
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
}
