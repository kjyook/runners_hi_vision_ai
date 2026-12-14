package com.runnershigh.service.supervision.engine;

import java.time.Instant;

/** 근거 사진 후보 프레임(해당 행동이 감지된 프레임). evidenceRef 는 학생 단말에 있는 사진의 참조 ID(ADR-0009, 서버에 원본 없음). */
public record FrameRef(String frameId, Instant capturedAt, String evidenceRef) {
}
