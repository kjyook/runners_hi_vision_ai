package com.runnershigh.supervisor.vision;

import com.runnershigh.supervisor.auth.PrincipalType;

/** GET /api/vision/me — 학생 기기가 자기 학생 정보를 확인 */
public record VisionMeResponse(PrincipalType principalType, long institutionId, Long studentId, String studentName, String seatLabel) {
}
