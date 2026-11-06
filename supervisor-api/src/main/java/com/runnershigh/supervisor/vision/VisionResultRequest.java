package com.runnershigh.supervisor.vision;

import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.FrameStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;

/**
 * POST /api/vision/results 요청(CLAUDE.md §6.1 초안). 신뢰도 등 알 수 없는 필드는 무시한다.
 * frameStatus 는 제안 필드(기본 OK). UNAVAILABLE 이면 categories 를 생략할 수 있다.
 */
public record VisionResultRequest(
        @NotNull Long studentId,
        @NotBlank @Size(max = 100) String sessionId,
        @NotBlank @Size(max = 100) String frameId,
        @NotNull OffsetDateTime capturedAt,
        @Size(max = 255) String imageRef,
        FrameStatus frameStatus,
        @Valid CategoriesPayload categories) {

    public FrameStatus effectiveStatus() {
        return frameStatus == null ? FrameStatus.OK : frameStatus;
    }

    public record CategoriesPayload(
            @NotNull Boolean presence,
            @NotNull Boolean lyingDown,
            @NotNull Boolean phoneUsage,
            @NotNull Boolean headDown,
            @NotNull Boolean handVisible) {

        public Categories toCategories() {
            return new Categories(presence, lyingDown, phoneUsage, headDown, handVisible);
        }
    }
}
