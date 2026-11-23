package com.runnershigh.supervisor.monitoring.engine;

import java.time.Instant;

/** 근거 이미지 후보 프레임(해당 행동이 감지된 프레임). imageRef 는 기존 학생 시스템의 이미지 참조값. */
public record FrameRef(String frameId, Instant capturedAt, String imageRef) {
}
