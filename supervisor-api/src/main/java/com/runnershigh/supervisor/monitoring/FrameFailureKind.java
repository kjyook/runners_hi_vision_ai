package com.runnershigh.supervisor.monitoring;

/** 프레임 판정 실패의 종류. 재시도 여부와 최종 상태를 정한다. */
public enum FrameFailureKind {
    /** 데이터 형식 오류: 같은 값으로 다시 시도해도 실패한다 → 즉시 FAILED_INVALID_DATA */
    INVALID_DATA,
    /** 일시적 서버 오류(DB 연결·잠금 대기·타임아웃): 제한된 횟수만큼 다시 시도 → 넘으면 FAILED_RETRY_EXHAUSTED */
    TRANSIENT,
    /** 분류되지 않은 오류(프로그램 오류 가능성) → 재시도 없이 FAILED */
    UNEXPECTED
}
