package com.runnershigh.supervisor.alert;

import com.runnershigh.supervisor.monitoring.engine.Behavior;
import java.time.Instant;
import java.util.List;

/** 알림 응답·실시간 메시지 공통 형태(CLAUDE.md §6.3). */
public record AlertView(
        long alertId,
        long eventId,
        /** NON_FOCUSED(비몰입 지속) | CHECK_NEEDED(카메라·연결 상태 확인 필요) — SPEC-016. 실시간 메시지의 type 과 겹치지 않게 alertType */
        String alertType,
        long studentId,
        String studentName,
        String seatLabel,
        String sessionId,
        Behavior reason,
        String message,
        Instant occurredAt,
        List<String> evidenceImageRefs,
        boolean acknowledged,
        Instant acknowledgedAt) {
}
