package com.runnershigh.supervisor.monitoring.engine;

/**
 * 감독관 화면의 학생 상태.
 * FOCUSED/SUSPECTED/NON_FOCUSED 는 행동 기반 3상태이고,
 * CHECK_REQUIRED 는 연결·카메라 문제로 판정할 수 없는 상태다(비몰입으로 취급하지 않는다).
 */
public enum MonitoringStatus {
    FOCUSED(0),
    SUSPECTED(1),
    NON_FOCUSED(2),
    CHECK_REQUIRED(-1);

    private final int severity;

    MonitoringStatus(int severity) {
        this.severity = severity;
    }

    /** 행동 기반 3상태의 강도. 통합 시 가장 강한 판정을 고른다. CHECK_REQUIRED 는 -1. */
    public int severity() {
        return severity;
    }

    public static MonitoringStatus stronger(MonitoringStatus a, MonitoringStatus b) {
        return a.severity >= b.severity ? a : b;
    }
}
