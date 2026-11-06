package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 비몰입 이벤트의 근거 이미지 참조(원본은 기존 학생 시스템에 있음). */
@Entity
@Table(name = "event_evidence_images")
public class EventEvidenceImage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false)
    private Long eventId;

    @Column(name = "image_ref", nullable = false)
    private String imageRef;

    @Column(name = "frame_id")
    private String frameId;

    @Column(name = "captured_at")
    private Instant capturedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "selection_type", nullable = false)
    private EvidenceType selectionType;

    protected EventEvidenceImage() {
    }

    public EventEvidenceImage(Long eventId, String imageRef, String frameId, Instant capturedAt, EvidenceType type) {
        this.eventId = eventId;
        this.imageRef = imageRef;
        this.frameId = frameId;
        this.capturedAt = capturedAt;
        this.selectionType = type;
    }

    public Long getEventId() {
        return eventId;
    }

    public String getImageRef() {
        return imageRef;
    }

    public Instant getCapturedAt() {
        return capturedAt;
    }

    public EvidenceType getSelectionType() {
        return selectionType;
    }
}
