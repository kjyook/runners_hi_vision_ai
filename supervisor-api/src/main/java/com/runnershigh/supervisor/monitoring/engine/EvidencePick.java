package com.runnershigh.supervisor.monitoring.engine;

import java.time.Instant;

public record EvidencePick(EvidenceType type, String frameId, Instant capturedAt, String imageRef) {
}
