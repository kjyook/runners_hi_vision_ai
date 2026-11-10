package com.runnershigh.supervisor.supervisor;

import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.BehaviorProgress;
import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import com.runnershigh.supervisor.monitoring.engine.MonitoringStatus;
import java.time.Instant;
import java.util.List;

/** 감독관 API 응답 형태. packages/contracts/src/supervisor.ts 와 같은 계약이다. */
public final class SupervisorViews {

    private SupervisorViews() {
    }

    /**
     * 세션 없음(NONE)이면 status 는 null 이다(정상 판정으로 합치지 않는다).
     * category 는 화면 3분류(비몰입/확인 필요/몰입)이며 학습 중(ACTIVE)일 때만 값이 있다.
     */
    public record StudentStatusView(
            long studentId,
            String name,
            String seatLabel,
            String sessionId,
            String sessionState,
            DisplayCategory category,
            DisplayCategory.CheckReason checkReason,
            MonitoringStatus status,
            Behavior reason,
            Instant statusChangedAt,
            Instant reasonStartedAt,
            Long durationSeconds,
            Instant lastFrameAt,
            Instant lastReceivedAt,
            Long openAlertId,
            Double nonFocusScore) {
    }

    public record StudentListResponse(Instant serverTime, long institutionId, List<StudentStatusView> students) {
    }

    public record ThresholdView(Behavior behavior, Long suspectAfterSeconds, Long nonFocusAfterSeconds) {
    }

    public record EvidenceImageView(EvidenceType selectionType, String imageRef, Instant capturedAt, String url) {
    }

    public record EventView(
            long eventId,
            Behavior reason,
            Instant startedAt,
            Instant confirmedAt,
            Instant endedAt,
            Long alertId,
            boolean acknowledged,
            List<EvidenceImageView> images) {
    }

    /** 학생 기기가 올린 최신 카메라 이미지(현재 세션). 없으면 null */
    public record LatestImageView(String imageRef, Instant capturedAt, String url) {
    }

    public record StudentDetailResponse(
            Instant serverTime,
            StudentStatusView student,
            LatestImageView latestImage,
            List<BehaviorProgress> behaviors,
            List<EventView> recentEvents,
            List<ThresholdView> thresholds) {
    }

    public record MeResponse(long supervisorId, String supervisorName, long institutionId, String institutionName) {
    }
}
