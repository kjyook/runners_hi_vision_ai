package com.runnershigh.supervisor.monitoring.engine;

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
        Categories categories,
        String imageRef) {

    public FrameInput {
        Objects.requireNonNull(frameId, "frameId");
        Objects.requireNonNull(capturedAt, "capturedAt");
        Objects.requireNonNull(receivedAt, "receivedAt");
        Objects.requireNonNull(frameStatus, "frameStatus");
        if (frameStatus == FrameStatus.OK && categories == null) {
            throw new IllegalArgumentException("OK 프레임에는 categories 가 필요합니다");
        }
    }

    public boolean analyzable() {
        return frameStatus == FrameStatus.OK;
    }
}
