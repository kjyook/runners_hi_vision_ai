package com.runnershigh.service.supervision.engine;

import java.time.Instant;

public record EvidencePick(EvidenceType type, String frameId, Instant capturedAt, String evidenceRef) {
}
