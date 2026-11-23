package com.runnershigh.supervisor.vision;

import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.FrameStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;

/**
 * POST /api/vision/results 요청(CLAUDE.md §6.1 초안, SPEC-014 v2). 알 수 없는 최상위 필드는 무시한다.
 * frameStatus 는 제안 필드(기본 OK). UNAVAILABLE 이면 categories 를 생략할 수 있다.
 * 카테고리 값은 true/false/"unknown" 또는 { value, confidence } 형태다({@link CategoryValue}).
 */
public record VisionResultRequest(
        @NotNull Long studentId,
        @NotBlank @Size(max = 100) String sessionId,
        @NotBlank @Size(max = 100) String frameId,
        @NotNull OffsetDateTime capturedAt,
        @Size(max = 64) String imageRef,
        FrameStatus frameStatus,
        @Valid CategoriesPayload categories) {

    public FrameStatus effectiveStatus() {
        return frameStatus == null ? FrameStatus.OK : frameStatus;
    }

    public record CategoriesPayload(
            @NotNull @Valid CategoryValue presence,
            @NotNull @Valid CategoryValue lyingDown,
            @NotNull @Valid CategoryValue phoneUsage,
            @NotNull @Valid CategoryValue headDown,
            @NotNull @Valid CategoryValue handVisible) {

        /** 모든 값이 확정되고 신뢰값이 없는 카테고리 */
        public static CategoriesPayload of(boolean presence, boolean lyingDown, boolean phoneUsage, boolean headDown,
                                           boolean handVisible) {
            return new CategoriesPayload(CategoryValue.of(presence), CategoryValue.of(lyingDown),
                    CategoryValue.of(phoneUsage), CategoryValue.of(headDown), CategoryValue.of(handVisible));
        }

        public Categories toCategories() {
            return new Categories(presence.value(), lyingDown.value(), phoneUsage.value(), headDown.value(),
                    handVisible.value());
        }

        public CategoryConfidences toConfidences() {
            return new CategoryConfidences(presence.confidence(), lyingDown.confidence(), phoneUsage.confidence(),
                    headDown.confidence(), handVisible.confidence());
        }
    }
}
