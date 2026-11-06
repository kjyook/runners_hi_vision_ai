import assert from "node:assert/strict";
import test from "node:test";
import {
  isFiveFactorObservation, isModelProvenance, isObservationHash, studyFactorKeys,
  validateCaptureSubmission, validateFocusObservation, validateObservationRevision,
  validateObservationSubmission, validateStoredCapture,
} from "../dist/service/observation.js";

// Contract fixtures only: no actual authentication provider, model, database or clock attestation.
function model(modelId = "model-a-v15") {
  return { modelId, modelArtifactSha256: "a".repeat(64), preprocessVersion: "preprocess-v1.0",
    decisionPolicyHash: "b".repeat(64) };
}
function capture(overrides = {}) {
  return {
    schemaVersion: 1, captureId: "capture-1", deviceId: "device-1", captureSequence: 0,
    facilityId: "facility-1", studentId: "student-1", sessionId: "session-1",
    capturedAt: "2026-11-03T03:00:00.000Z", captureStreamId: "stream-1", capturePurpose: "study_analysis",
    samplingPolicyVersion: "sampling-v1", analysisScheduleVersion: "schedule-v1", analysisSlotId: "slot-1",
    analysisEligibility: "eligible", clockSyncId: "clock-1", clockUncertaintyMs: 12,
    targetScope: "assigned_study_place", imageRef: { evidenceId: "evidence-1", contentHash: "c".repeat(64) },
    ...overrides,
  };
}
function factors(overrides = {}) {
  return { person_visible: "yes", phone_interaction: "no", head_down: "yes", reading_or_writing: "yes", desk_resting: "no", ...overrides };
}
function focus(overrides = {}) {
  return {
    schemaVersion: 1, captureId: "capture-1", status: "success", model: model("model-b-v1"),
    labelSchemaVersion: "focus-label-v1", calibrationVersion: "calibration-v1",
    studyVisualSupport: "yes", rawScore: 0.7, calibratedScore: 0.8, knownProbability: 0.9,
    headDirection: { horizontal: "center", vertical: "down" }, gazeDirection: "down",
    visibility: { eyes: "visible", face: "visible", hands: "visible", book: "visible" }, reason: null,
    ...overrides,
  };
}
function unavailableFocus(status, overrides = {}) {
  return focus({
    status, model: null, labelSchemaVersion: null, calibrationVersion: null,
    studyVisualSupport: null, rawScore: null, calibratedScore: null, knownProbability: null,
    headDirection: null, gazeDirection: null, visibility: null,
    reason: status === "incompatible" ? "incompatible_model" : status === "not_run" ? "not_requested" : "model_error",
    ...overrides,
  });
}
function observation(overrides = {}) {
  return {
    schemaVersion: 1, observationId: "observation-1", captureId: "capture-1", analysisRevision: 1,
    analyzedAt: "2026-11-03T03:00:01.000Z", inferenceStatus: "success", factors: factors(),
    failureReason: null, model: model(), focus: null, ...overrides,
  };
}
function storedCapture(overrides = {}) {
  return { submission: capture(), receivedAt: "2026-11-03T03:00:02.000Z", associationStatus: "matched",
    assignmentRevision: "assignment-v1", timeTrust: "verified", ...overrides };
}
function accepted(result) {
  assert.equal(result.ok, true, JSON.stringify(result));
  return result.value;
}
function rejected(result, code) {
  assert.equal(result.ok, false);
  assert.ok(result.issues.length > 0);
  if (code) assert.equal(result.issues[0].code, code);
}

test("capture metadata is accepted without image bytes and returned as a detached value", () => {
  const input = capture();
  const value = accepted(validateCaptureSubmission(input));
  assert.deepEqual(value, input);
  assert.notEqual(value, input);
  input.imageRef.contentHash = "d".repeat(64);
  assert.equal(value.imageRef.contentHash, "c".repeat(64));
});

test("missing image and unmeasured clock remain null rather than fabricated zero values", () => {
  const value = accepted(validateCaptureSubmission(capture({ imageRef: null, clockSyncId: null, clockUncertaintyMs: null })));
  assert.equal(value.imageRef, null);
  assert.equal(value.clockUncertaintyMs, null);
  assert.equal(accepted(validateCaptureSubmission(capture({ clockUncertaintyMs: 0 }))).clockUncertaintyMs, 0);
});

test("client capture cannot supply server attestation, raw data, local paths or embeddings", () => {
  for (const [field, value] of Object.entries({ receivedAt: "2026-11-03T03:00:02.000Z", associationStatus: "matched",
    assignmentRevision: "assignment-v1", timeTrust: "verified", localPath: "/student/image.jpg",
    imageBytes: "base64", embedding: [0.1], serviceDate: "2026-11-03" })) {
    rejected(validateCaptureSubmission(capture({ [field]: value })));
  }
  rejected(validateCaptureSubmission(capture({ imageRef: { evidenceId: "evidence-1", contentHash: "c".repeat(64), localPath: "/private/image.jpg" } })));
});

test("capture requires every versioned field and rejects malformed envelopes", () => {
  for (const input of [null, [], "capture", 1, capture({ schemaVersion: 2 })]) rejected(validateCaptureSubmission(input));
  for (const key of Object.keys(capture())) {
    const input = capture();
    delete input[key];
    rejected(validateCaptureSubmission(input));
  }
  for (const key of ["captureId", "deviceId", "facilityId", "studentId", "captureStreamId", "sessionId", "analysisSlotId", "clockSyncId"]) {
    rejected(validateCaptureSubmission(capture({ [key]: "../unsafe" })), "invalid_id");
  }
});

test("capture sequences and clock uncertainty reject non-finite, negative and invalid values", () => {
  for (const value of [-1, 0.5, Number.MAX_SAFE_INTEGER + 1, NaN, Infinity, "1", null])
    rejected(validateCaptureSubmission(capture({ captureSequence: value })));
  for (const value of [-1, Number.MAX_SAFE_INTEGER + 1, NaN, Infinity, "0"])
    rejected(validateCaptureSubmission(capture({ clockUncertaintyMs: value })));
  assert.equal(accepted(validateCaptureSubmission(capture({ captureSequence: Number.MAX_SAFE_INTEGER, clockUncertaintyMs: 0.5 }))).clockUncertaintyMs, 0.5);
});

test("measurement references and scheduled slots require their matching metadata", () => {
  rejected(validateCaptureSubmission(capture({ clockSyncId: null })));
  rejected(validateCaptureSubmission(capture({ clockUncertaintyMs: null })));
  rejected(validateCaptureSubmission(capture({ analysisScheduleVersion: null })));
  accepted(validateCaptureSubmission(capture({ analysisScheduleVersion: null, analysisSlotId: null, analysisEligibility: "unknown" })));
});

test("capture time is a real canonical UTC instant, not a parseable approximation", () => {
  for (const capturedAt of ["2026-02-30T03:00:00.000Z", "2026-11-03T03:00:00Z", "2026-11-03T12:00:00.000+09:00",
    "2026-11-03", "2026-11-03T24:00:00.000Z", "invalid", 0])
    rejected(validateCaptureSubmission(capture({ capturedAt })), "invalid_time");
});

test("unresolved target and non-analysis capture paths remain explicit metadata", () => {
  for (const capturePurpose of ["study_analysis", "general", "cctv", "manual"]) {
    const value = accepted(validateCaptureSubmission(capture({ targetScope: "unresolved", capturePurpose, analysisEligibility: "ineligible" })));
    assert.equal(value.targetScope, "unresolved");
    assert.equal(value.capturePurpose, capturePurpose);
  }
  for (const overrides of [{ targetScope: "whole_room" }, { capturePurpose: "webcam" }, { analysisEligibility: true }, { samplingPolicyVersion: "" }])
    rejected(validateCaptureSubmission(capture(overrides)));
});

test("server record separates matched, outside-session and unresolved attribution", () => {
  accepted(validateStoredCapture(storedCapture()));
  accepted(validateStoredCapture(storedCapture({ submission: capture({ sessionId: null }), associationStatus: "outside_session", assignmentRevision: null })));
  accepted(validateStoredCapture(storedCapture({ associationStatus: "unresolved", assignmentRevision: null, timeTrust: "unverified" })));
  rejected(validateStoredCapture(storedCapture({ submission: capture({ sessionId: null }) })));
  rejected(validateStoredCapture(storedCapture({ assignmentRevision: null })));
  rejected(validateStoredCapture(storedCapture({ associationStatus: "outside_session" })));
  rejected(validateStoredCapture(storedCapture({ associationStatus: "unresolved" })));
  rejected(validateStoredCapture(storedCapture({ associationStatus: "trusted_client" })));
});

test("server clock trust needs measurement references and never rewrites a quarantined timestamp", () => {
  const unmeasured = capture({ clockSyncId: null, clockUncertaintyMs: null });
  rejected(validateStoredCapture(storedCapture({ submission: unmeasured })));
  accepted(validateStoredCapture(storedCapture({ submission: unmeasured, timeTrust: "unverified" })));
  const futureCapture = capture({ capturedAt: "2026-11-04T03:00:00.000Z" });
  assert.equal(accepted(validateStoredCapture(storedCapture({ submission: futureCapture, timeTrust: "quarantined" }))).submission.capturedAt, futureCapture.capturedAt);
  rejected(validateStoredCapture(storedCapture({ receivedAt: "yesterday" })), "invalid_time");
  rejected(validateStoredCapture(storedCapture({ trusted: true })));
});

test("same pixels in different captures retain different capture identities", () => {
  const first = accepted(validateCaptureSubmission(capture()));
  const second = accepted(validateCaptureSubmission(capture({ captureId: "capture-2", captureSequence: 1, capturedAt: "2026-11-03T03:01:00.000Z" })));
  assert.equal(first.imageRef.contentHash, second.imageRef.contentHash);
  assert.notEqual(first.captureId, second.captureId);
  assert.notEqual(first.capturedAt, second.capturedAt);
});

test("five-factor contract preserves combined reading/writing and tri-state values", () => {
  assert.deepEqual(studyFactorKeys, ["person_visible", "phone_interaction", "head_down", "reading_or_writing", "desk_resting"]);
  const allUnknown = Object.fromEntries(studyFactorKeys.map((key) => [key, "unknown"]));
  assert.equal(isFiveFactorObservation(allUnknown), true);
  assert.deepEqual(accepted(validateObservationSubmission(observation({ factors: allUnknown }))).factors, allUnknown);
  for (const key of studyFactorKeys) {
    const missing = factors();
    delete missing[key];
    assert.equal(isFiveFactorObservation(missing), false);
    for (const value of [true, 0, null, "not_applicable", "YES"]) assert.equal(isFiveFactorObservation(factors({ [key]: value })), false);
  }
  assert.equal(isFiveFactorObservation(factors({ reading: "yes", writing: "no" })), false);
  assert.equal(isFiveFactorObservation([]), false);
});

test("contradictory factor observations are preserved for downstream exclusion rather than silently corrected", () => {
  const input = factors({ person_visible: "no", phone_interaction: "yes", reading_or_writing: "yes" });
  assert.deepEqual(accepted(validateObservationSubmission(observation({ factors: input }))).factors, input);
});

test("execution failure and skipped inference remain distinct from five successful unknowns", () => {
  for (const inferenceStatus of ["failed", "skipped"]) {
    const result = accepted(validateObservationSubmission(observation({ inferenceStatus, factors: null, failureReason: "unspecified" })));
    assert.equal(result.inferenceStatus, inferenceStatus);
    assert.equal(result.factors, null);
    rejected(validateObservationSubmission(observation({ inferenceStatus, failureReason: "unspecified" })));
    rejected(validateObservationSubmission(observation({ inferenceStatus, factors: null, failureReason: null })));
  }
  rejected(validateObservationSubmission(observation({ factors: null })));
  rejected(validateObservationSubmission(observation({ failureReason: "model_error" })));
  rejected(validateObservationSubmission(observation({ inferenceStatus: "failed", factors: null, failureReason: "invented_occlusion" })));
});

test("observation retry payload cannot claim receipt, ownership or compatibility", () => {
  for (const [key, value] of Object.entries({ receivedAt: "2026-11-03T03:00:02.000Z", compatibility: "compatible",
    facilityId: "facility-1", studentId: "student-1", localPath: "/image.jpg", logits: [0.8], embedding: [1] }))
    rejected(validateObservationSubmission(observation({ [key]: value })));
  for (const key of Object.keys(observation())) {
    const input = observation();
    delete input[key];
    rejected(validateObservationSubmission(input));
  }
});

test("reanalysis keeps captureId while using a positive safe revision and independent observationId", () => {
  const first = accepted(validateObservationSubmission(observation()));
  const second = accepted(validateObservationSubmission(observation({ observationId: "observation-2", analysisRevision: 2 })));
  assert.equal(first.captureId, second.captureId);
  assert.notEqual(first.observationId, second.observationId);
  for (const analysisRevision of [0, -1, 1.5, Number.MAX_SAFE_INTEGER + 1, Infinity, NaN, "2"])
    rejected(validateObservationSubmission(observation({ analysisRevision })));
  rejected(validateObservationSubmission(observation({ analyzedAt: "2026-02-30T03:00:01.000Z" })), "invalid_time");
  rejected(validateObservationSubmission(observation({ schemaVersion: 2 })));
});

test("model provenance validates full hashes and version fields without interpreting scores", () => {
  assert.equal(isModelProvenance(model()), true);
  assert.equal(isObservationHash("a".repeat(64)), true);
  for (const invalidHash of ["a".repeat(63), "A".repeat(64), "g".repeat(64), `sha256:${"a".repeat(64)}`, "", null]) {
    assert.equal(isObservationHash(invalidHash), false);
    rejected(validateObservationSubmission(observation({ model: { ...model(), modelArtifactSha256: invalidHash } })));
    rejected(validateObservationSubmission(observation({ model: { ...model(), decisionPolicyHash: invalidHash } })));
    rejected(validateCaptureSubmission(capture({ imageRef: { evidenceId: "evidence-1", contentHash: invalidHash } })));
  }
  for (const versionValue of ["", "/tmp/model", "version with spaces", "v".repeat(129), 1]) {
    assert.equal(isModelProvenance({ ...model(), preprocessVersion: versionValue }), false);
    assert.equal(isModelProvenance({ ...model(), modelId: versionValue }), false);
  }
  assert.equal(isModelProvenance({ ...model(), localModelPath: "/model.onnx" }), false);
});

test("A and B inference results remain independent in both failure directions", () => {
  for (const status of ["failed", "not_run", "incompatible"]) {
    const value = accepted(validateObservationSubmission(observation({ focus: unavailableFocus(status) })));
    assert.deepEqual(value.factors, factors());
    assert.equal(value.focus.status, status);
    assert.equal(value.focus.calibratedScore, null);
  }
  const value = accepted(validateObservationSubmission(observation({ inferenceStatus: "failed", factors: null, failureReason: "model_error", focus: focus() })));
  assert.equal(value.factors, null);
  assert.equal(value.focus.status, "success");
  assert.equal(value.focus.calibratedScore, 0.8);
});

test("unknown support keeps diagnostic probabilities but requires an explicit abstention reason", () => {
  const value = accepted(validateFocusObservation(focus({ studyVisualSupport: "unknown", reason: "unspecified" })));
  assert.equal(value.studyVisualSupport, "unknown");
  assert.equal(value.calibratedScore, 0.8);
  rejected(validateFocusObservation(focus({ studyVisualSupport: "unknown", reason: null })));
  rejected(validateFocusObservation(focus({ studyVisualSupport: "unknown", reason: "invented_hidden_hands" })));
});

test("label-only successful B output does not invent probabilities or calibration", () => {
  const value = accepted(validateFocusObservation(focus({ rawScore: null, calibratedScore: null, knownProbability: null, calibrationVersion: null })));
  assert.equal(value.rawScore, null);
  assert.equal(value.calibratedScore, null);
  assert.equal(value.knownProbability, null);
  assert.equal(value.calibrationVersion, null);
});

test("all probabilities reject invalid numbers and preserve actual zero and one", () => {
  for (const key of ["rawScore", "calibratedScore", "knownProbability"]) {
    for (const value of [-0.01, 1.01, Infinity, -Infinity, NaN, "0.8", undefined])
      rejected(validateFocusObservation(focus({ [key]: value })));
    for (const value of [0, 1]) assert.equal(accepted(validateFocusObservation(focus({ [key]: value })))[key], value);
  }
});

test("calibrated values require calibration provenance and success requires model and label schema", () => {
  rejected(validateFocusObservation(focus({ calibrationVersion: null })));
  rejected(validateFocusObservation(focus({ model: null })));
  rejected(validateFocusObservation(focus({ labelSchemaVersion: null })));
  rejected(validateFocusObservation(focus({ calibrationVersion: "" })));
  const rawOnly = accepted(validateFocusObservation(focus({ calibratedScore: null, calibrationVersion: null })));
  assert.equal(rawOnly.rawScore, 0.7);
  assert.equal(rawOnly.calibratedScore, null);
});

test("non-success B outputs require null predictions and an explicit execution reason", () => {
  for (const status of ["failed", "not_run", "incompatible"]) {
    const value = accepted(validateFocusObservation(unavailableFocus(status, { model: model("model-b-v1"), labelSchemaVersion: "focus-v1" })));
    assert.equal(value.status, status);
    assert.equal(value.model.modelId, "model-b-v1");
    rejected(validateFocusObservation(unavailableFocus(status, { reason: null })));
    for (const [key, prediction] of Object.entries({ studyVisualSupport: "no", rawScore: 0, calibratedScore: 0, knownProbability: 0,
      headDirection: { horizontal: "unknown", vertical: "unknown" }, gazeDirection: "unknown", visibility: focus().visibility }))
      rejected(validateFocusObservation(unavailableFocus(status, { [key]: prediction })));
  }
});

test("unobservable eyes and face cannot supply guessed directions", () => {
  for (const eyes of ["occluded", "out_of_frame", "unknown"]) {
    rejected(validateFocusObservation(focus({ visibility: { ...focus().visibility, eyes } })));
    accepted(validateFocusObservation(focus({ gazeDirection: "unknown", visibility: { ...focus().visibility, eyes } })));
  }
  for (const face of ["occluded", "out_of_frame", "unknown"]) {
    rejected(validateFocusObservation(focus({ visibility: { ...focus().visibility, face } })));
    accepted(validateFocusObservation(focus({ headDirection: { horizontal: "unknown", vertical: "unknown" }, visibility: { ...focus().visibility, face } })));
  }
});

test("book and hands outside the image do not force a negative learning label", () => {
  const value = accepted(validateFocusObservation(focus({ visibility: { eyes: "visible", face: "visible", hands: "out_of_frame", book: "out_of_frame" } })));
  assert.equal(value.studyVisualSupport, "yes");
  assert.equal(value.calibratedScore, 0.8);
  assert.equal(value.visibility.book, "out_of_frame");
});

test("focus schema rejects missing fields, unsupported values, raw image payload and embeddings", () => {
  for (const input of [null, [], 1, focus({ status: "pending" }), focus({ schemaVersion: 2 }), focus({ studyVisualSupport: true }),
    focus({ headDirection: { horizontal: "center" } }), focus({ gazeDirection: "looking_at_book" }), focus({ visibility: { face: "visible" } }),
    focus({ headDirection: { horizontal: "center", vertical: "down", confidence: 1 } }), focus({ embedding: [0.1] }), focus({ imageBytes: "base64" })])
    rejected(validateFocusObservation(input));
  for (const key of Object.keys(focus())) {
    const input = focus();
    delete input[key];
    rejected(validateFocusObservation(input));
  }
});

test("B result must refer to the same capture as its parent observation", () => {
  rejected(validateObservationSubmission(observation({ focus: focus({ captureId: "capture-2" }) })), "scope_mismatch");
  accepted(validateObservationSubmission(observation({ focus: focus() })));
});

test("validated observation detaches every nested mutable input record", () => {
  const input = observation({ focus: focus() });
  const value = accepted(validateObservationSubmission(input));
  input.model.modelId = "changed-a";
  input.factors.person_visible = "no";
  input.focus.model.modelId = "changed-b";
  input.focus.headDirection.vertical = "up";
  input.focus.visibility.book = "unknown";
  assert.equal(value.model.modelId, "model-a-v15");
  assert.equal(value.factors.person_visible, "yes");
  assert.equal(value.focus.model.modelId, "model-b-v1");
  assert.equal(value.focus.headDirection.vertical, "down");
  assert.equal(value.focus.visibility.book, "visible");
});

test("server observation revision keeps receipt and compatibility outside retry payload", () => {
  for (const compatibility of ["compatible", "unverified", "incompatible"]) {
    const value = accepted(validateObservationRevision({ submission: observation(), receivedAt: "2026-11-03T03:00:02.000Z", compatibility }));
    assert.equal(value.compatibility, compatibility);
    assert.equal(Object.hasOwn(value.submission, "receivedAt"), false);
    assert.equal(Object.hasOwn(value.submission, "compatibility"), false);
  }
  rejected(validateObservationRevision({ submission: observation(), receivedAt: "today", compatibility: "compatible" }), "invalid_time");
  rejected(validateObservationRevision({ submission: observation(), receivedAt: "2026-11-03T03:00:02.000Z", compatibility: "client_verified" }));
  rejected(validateObservationRevision({ submission: observation(), receivedAt: "2026-11-03T03:00:02.000Z", compatibility: "compatible", imageBytes: "base64" }));
});
