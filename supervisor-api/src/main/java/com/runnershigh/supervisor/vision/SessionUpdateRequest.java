package com.runnershigh.supervisor.vision;

import jakarta.validation.constraints.NotNull;

/** PATCH /api/vision/sessions/{sessionId} — 기존 세션 API 확인 전 제안 계약 */
public record SessionUpdateRequest(@NotNull SessionState state) {
}
