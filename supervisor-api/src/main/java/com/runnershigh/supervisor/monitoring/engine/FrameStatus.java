package com.runnershigh.supervisor.monitoring.engine;

/**
 * 프레임 분석 가능 여부. UNAVAILABLE 은 카메라 꺼짐·분석 실패 등으로 카테고리가 없는 프레임(제안 계약).
 */
public enum FrameStatus {
    OK,
    UNAVAILABLE
}
