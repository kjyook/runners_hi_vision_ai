package com.runnershigh.service.supervision.engine;

import java.time.Instant;
import java.util.Objects;

/**
 * 엔진이 받는 프레임 한 장. 판정 시간은 항상 capturedAt(캡처 시각) 기준이다.
 * receivedAt 은 연결 끊김(stale) 판단에만 쓴다.
 */
public record FrameInput(
        String frameId,
        Instant capturedAt,
        Instant receivedAt,
        FrameStatus frameStatus,
        StudyFactors factors,
        String evidenceRef) {

    public FrameInput {
        Objects.requireNonNull(frameId, "frameId");
        Objects.requireNonNull(capturedAt, "capturedAt");
        Objects.requireNonNull(receivedAt, "receivedAt");
        Objects.requireNonNull(frameStatus, "frameStatus");
        if (frameStatus == FrameStatus.OK && factors == null) {
            throw new IllegalArgumentException("OK 프레임에는 다섯 관찰 값이 필요합니다");
        }
    }

    public boolean analyzable() {
        return frameStatus == FrameStatus.OK;
    }
}
