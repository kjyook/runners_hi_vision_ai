package com.runnershigh.supervisor.supervisor;

import com.runnershigh.supervisor.monitoring.engine.MonitoringStatus;

/**
 * 감독관 화면의 3개 분류(2026-11-06 결정): 비몰입 / 확인 필요 / 몰입.
 * 확인 필요 = 의심(SUSPECTED) + 카메라·연결 문제(CHECK_REQUIRED). 판정 상태 자체는 4개로 유지한다.
 * 학습 세션이 없거나 휴식·종료 중이면 분류하지 않는다(null).
 */
public enum DisplayCategory {
    NON_FOCUSED,
    CHECK_NEEDED,
    FOCUSED;

    public enum CheckReason {
        /** 행동이 이어지는 중(의심) */
        SUSPECTED_BEHAVIOR,
        /** 카메라 분석 불가·수신 끊김 */
        CAMERA_OR_CONNECTION
    }

    public static DisplayCategory of(MonitoringStatus status) {
        if (status == null) {
            return null;
        }
        return switch (status) {
            case NON_FOCUSED -> NON_FOCUSED;
            case SUSPECTED, CHECK_REQUIRED -> CHECK_NEEDED;
            case FOCUSED -> FOCUSED;
        };
    }

    public static CheckReason checkReason(MonitoringStatus status) {
        if (status == MonitoringStatus.SUSPECTED) {
            return CheckReason.SUSPECTED_BEHAVIOR;
        }
        if (status == MonitoringStatus.CHECK_REQUIRED) {
            return CheckReason.CAMERA_OR_CONNECTION;
        }
        return null;
    }
}
