package com.runnershigh.supervisor.monitoring;

/** 이벤트(= 감독관 알림) 종류(SPEC-016). */
public enum EventKind {
    /** 비몰입 진입(자리 이탈·폰 사용 지속·엎드림 지속·애매). 사유(reason)가 있다 */
    NON_FOCUSED,
    /** 카메라·연결 문제로 상태 확인 필요(CHECK_REQUIRED) 진입. 사유 없음, 근거 이미지 없음 */
    CHECK_NEEDED
}
