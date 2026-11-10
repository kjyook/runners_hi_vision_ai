package com.runnershigh.supervisor.vision;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 학생 기기가 올린 캡처 이미지의 메타데이터. 원본 바이트는 ImageStore 에 있다. */
@Entity
@Table(name = "vision_images")
public class VisionImage {

    @Id
    @Column(name = "image_ref", length = 64)
    private String imageRef;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "session_id", nullable = false)
    private String sessionId;

    @Column(name = "frame_id", nullable = false)
    private String frameId;

    @Column(name = "content_type", nullable = false)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private int sizeBytes;

    @Column(nullable = false)
    private String sha256;

    @Column(name = "captured_at", nullable = false)
    private Instant capturedAt;

    @Column(name = "stored_at", nullable = false)
    private Instant storedAt;

    protected VisionImage() {
    }

    public VisionImage(String imageRef, Long studentId, String sessionId, String frameId, String contentType,
                       int sizeBytes, String sha256, Instant capturedAt, Instant storedAt) {
        this.imageRef = imageRef;
        this.studentId = studentId;
        this.sessionId = sessionId;
        this.frameId = frameId;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.sha256 = sha256;
        this.capturedAt = capturedAt;
        this.storedAt = storedAt;
    }

    public String getImageRef() {
        return imageRef;
    }

    public Long getStudentId() {
        return studentId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public Instant getCapturedAt() {
        return capturedAt;
    }

    public int getSizeBytes() {
        return sizeBytes;
    }

    public String getSha256() {
        return sha256;
    }

    public String getFrameId() {
        return frameId;
    }
}
