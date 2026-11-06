package com.runnershigh.supervisor.monitoring;

/** 트랜잭션 커밋 후 실시간 전송을 위한 내부 이벤트 */
public final class MonitoringEvents {

    private MonitoringEvents() {
    }

    /** 프레임이 PENDING 으로 저장됨 → 커밋 후 해당 학생 레인에 판정 작업 예약 */
    public record FramesAccepted(long studentId) {
    }

    public record StudentStatusChanged(long institutionId, long studentId) {
    }

    public record AlertRaised(long alertId) {
    }

    public record AlertAcknowledged(long alertId) {
    }
}
