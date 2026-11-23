package com.runnershigh.supervisor.alert;

import com.runnershigh.supervisor.monitoring.engine.Behavior;

/** 알림 문구. 판정을 단정하지 않고 "확인 필요" 로 표현한다. */
public final class AlertMessages {

    private AlertMessages() {
    }

    /** 카메라·연결 문제(CHECK_REQUIRED) 알림 문구 */
    public static final String CHECK_NEEDED = "카메라·연결 상태 확인이 필요합니다.";

    public static String of(Behavior reason) {
        if (reason == null) {
            return CHECK_NEEDED;
        }
        return switch (reason) {
            case PHONE_USAGE -> "휴대폰 사용이 지속되어 확인이 필요합니다.";
            case LYING_DOWN -> "엎드린 자세가 지속되어 확인이 필요합니다.";
            case ABSENCE -> "자리 비움이 지속되어 확인이 필요합니다.";
            case AMBIGUOUS -> "판단이 어려운 자세가 지속되어 확인이 필요합니다.";
        };
    }
}
