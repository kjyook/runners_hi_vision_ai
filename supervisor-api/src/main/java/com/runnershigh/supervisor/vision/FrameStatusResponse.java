package com.runnershigh.supervisor.vision;

import com.runnershigh.supervisor.monitoring.engine.MonitoringStatus;
import java.time.Instant;

/** GET /api/vision/frames/{frameId} — 보낸 프레임의 처리 여부 확인 */
public record FrameStatusResponse(
        String frameId,
        FrameOutcome outcome,
        Instant capturedAt,
        Instant receivedAt,
        Instant processedAt,
        String imageRef,
        MonitoringStatus currentStatus) {
}
