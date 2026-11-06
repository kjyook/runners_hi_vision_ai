import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceContractIssueCode, type ServiceValidation,
} from "./identity.js";

/** The service's five postprocessed observations; the four-axis experiment remains unchanged. */
export const studyFactorKeys = ["person_visible", "phone_interaction", "head_down", "reading_or_writing", "desk_resting"] as const;
export type StudyFactor = typeof studyFactorKeys[number];
export type StudyFactorValue = "yes" | "no" | "unknown";
export type FiveFactorObservation = Readonly<Record<StudyFactor, StudyFactorValue>>;
export interface ModelProvenance {
  readonly modelId: string;
  readonly modelArtifactSha256: string;
  readonly preprocessVersion: string;
  readonly decisionPolicyHash: string;
}

/**
 * A minimal opaque pointer, not a local path or an image upload.
 * SPEC-008 owns the full LocalEvidenceRef, its transport and storage lifecycle.
 * Capture/observation ingestion must also work with imageRef=null.
 */
export interface EvidencePointer { readonly evidenceId: string; readonly contentHash: string }
export type CapturePurpose = "study_analysis" | "general" | "cctv" | "manual";
export type AnalysisEligibility = "eligible" | "ineligible" | "unknown";
export interface CaptureSubmission {
  readonly schemaVersion: 1;
  readonly captureId: string;
  readonly deviceId: string;
  readonly captureSequence: number;
  /** Untrusted client claims. The receiving adapter must authenticate and resolve their attribution. */
  readonly facilityId: string;
  readonly studentId: string;
  readonly sessionId: string | null;
  readonly capturedAt: string;
  readonly captureStreamId: string;
  readonly capturePurpose: CapturePurpose;
  readonly samplingPolicyVersion: string;
  readonly analysisScheduleVersion: string | null;
  readonly analysisSlotId: string | null;
  readonly analysisEligibility: AnalysisEligibility;
  /** Client measurement references are not proof of a trusted capture clock. */
  readonly clockSyncId: string | null;
  readonly clockUncertaintyMs: number | null;
  readonly targetScope: "assigned_study_place" | "unresolved";
  readonly imageRef: EvidencePointer | null;
}
/** Only the server adapter creates this record after checking identity, session and clock evidence. */
export interface StoredCapture {
  readonly submission: CaptureSubmission;
  readonly receivedAt: string;
  readonly associationStatus: "matched" | "outside_session" | "unresolved";
  readonly assignmentRevision: string | null;
  readonly timeTrust: "verified" | "unverified" | "quarantined";
}

export type VisibilityValue = "visible" | "occluded" | "out_of_frame" | "unknown";
export interface FocusVisibility {
  readonly eyes: VisibilityValue;
  readonly face: VisibilityValue;
  readonly hands: VisibilityValue;
  readonly book: VisibilityValue;
}
export interface HeadDirection {
  readonly horizontal: "left" | "center" | "right" | "unknown";
  readonly vertical: "up" | "level" | "down" | "unknown";
}
export type GazeDirection = "front" | "down" | "left" | "right" | "up" | "unknown";
export type ObservationFailureReason = "model_error" | "model_unavailable" | "cancelled" | "unsupported_input"
  | "resource_limit" | "not_requested" | "session_inactive" | "schedule_ineligible" | "unspecified";
export type FocusReason = ObservationFailureReason | "incompatible_model" | "insufficient_visibility" | "unsupported_view" | "ambiguous_activity";
/**
 * Scores are P(study_visual_support=yes | known), not mental concentration.
 * Even success+unknown may retain diagnostic probabilities; consumers MUST require
 * a known label, supported model and validated calibration before aggregating them.
 * Null is an unavailable value, never an implicit zero. No image embeddings are accepted.
 */
export interface FocusObservation {
  readonly schemaVersion: 1;
  readonly captureId: string;
  readonly status: "success" | "failed" | "not_run" | "incompatible";
  readonly model: ModelProvenance | null;
  readonly labelSchemaVersion: string | null;
  readonly calibrationVersion: string | null;
  readonly studyVisualSupport: StudyFactorValue | null;
  readonly rawScore: number | null;
  readonly calibratedScore: number | null;
  readonly knownProbability: number | null;
  readonly headDirection: HeadDirection | null;
  readonly gazeDirection: GazeDirection | null;
  readonly visibility: FocusVisibility | null;
  readonly reason: FocusReason | null;
}
export interface ObservationSubmission {
  readonly schemaVersion: 1;
  readonly observationId: string;
  readonly captureId: string;
  readonly analysisRevision: number;
  readonly analyzedAt: string;
  readonly inferenceStatus: "success" | "failed" | "skipped";
  readonly factors: FiveFactorObservation | null;
  readonly failureReason: ObservationFailureReason | null;
  readonly model: ModelProvenance;
  readonly focus: FocusObservation | null;
}
/** The server receipt is outside the immutable retry payload. Compatibility is server-owned. */
export interface ObservationRevision {
  readonly submission: ObservationSubmission;
  readonly receivedAt: string;
  readonly compatibility: "compatible" | "unverified" | "incompatible";
}

const captureKeys = ["schemaVersion", "captureId", "deviceId", "captureSequence", "facilityId", "studentId", "sessionId", "capturedAt",
  "captureStreamId", "capturePurpose", "samplingPolicyVersion", "analysisScheduleVersion", "analysisSlotId", "analysisEligibility",
  "clockSyncId", "clockUncertaintyMs", "targetScope", "imageRef"] as const;
const provenanceKeys = ["modelId", "modelArtifactSha256", "preprocessVersion", "decisionPolicyHash"] as const;
const observationKeys = ["schemaVersion", "observationId", "captureId", "analysisRevision", "analyzedAt", "inferenceStatus", "factors", "failureReason", "model", "focus"] as const;
const focusKeys = ["schemaVersion", "captureId", "status", "model", "labelSchemaVersion", "calibrationVersion", "studyVisualSupport",
  "rawScore", "calibratedScore", "knownProbability", "headDirection", "gazeDirection", "visibility", "reason"] as const;
const failureReasons: readonly string[] = ["model_error", "model_unavailable", "cancelled", "unsupported_input", "resource_limit", "not_requested", "session_inactive", "schedule_ineligible", "unspecified"];
const focusReasons: readonly string[] = [...failureReasons, "incompatible_model", "insufficient_visibility", "unsupported_view", "ambiguous_activity"];
const member = (value: unknown, allowed: readonly string[]): value is string => typeof value === "string" && allowed.includes(value);
const nullableId = (value: unknown): value is string | null => value === null || isServiceId(value);
const version = (value: unknown): value is string => typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value);
const nullableVersion = (value: unknown): value is string | null => value === null || version(value);
const count = (value: unknown): value is number => typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
const probability = (value: unknown): value is number => typeof value === "number" && Number.isFinite(value) && value >= 0 && value <= 1;
const nullableProbability = (value: unknown): value is number | null => value === null || probability(value);
function invalid<T>(path: string, code: ServiceContractIssueCode = "invalid_shape"): ServiceValidation<T> {
  return { ok: false, issues: [{ code, path }] };
}
export function isObservationHash(value: unknown): value is string {
  return typeof value === "string" && /^[a-f0-9]{64}$/.test(value);
}
export function isFiveFactorObservation(value: unknown): value is FiveFactorObservation {
  return isServiceRecord(value) && hasServiceKeys(value, studyFactorKeys)
    && studyFactorKeys.every((key) => member(value[key], ["yes", "no", "unknown"]));
}
export function isModelProvenance(value: unknown): value is ModelProvenance {
  return isServiceRecord(value) && hasServiceKeys(value, provenanceKeys) && version(value.modelId)
    && isObservationHash(value.modelArtifactSha256) && version(value.preprocessVersion) && isObservationHash(value.decisionPolicyHash);
}
function isEvidencePointer(value: unknown): value is EvidencePointer {
  return isServiceRecord(value) && hasServiceKeys(value, ["evidenceId", "contentHash"])
    && isServiceId(value.evidenceId) && isObservationHash(value.contentHash);
}

export function validateCaptureSubmission(value: unknown): ServiceValidation<CaptureSubmission> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, captureKeys) || value.schemaVersion !== 1)
    return invalid("capture");
  if (![value.captureId, value.deviceId, value.facilityId, value.studentId, value.captureStreamId].every(isServiceId)
    || !nullableId(value.sessionId) || !nullableId(value.analysisSlotId) || !nullableId(value.clockSyncId))
    return invalid("capture.identity", "invalid_id");
  if (!isServiceInstant(value.capturedAt)) return invalid("capture.capturedAt", "invalid_time");
  if (!count(value.captureSequence) || !version(value.samplingPolicyVersion) || !nullableVersion(value.analysisScheduleVersion)
    || !member(value.capturePurpose, ["study_analysis", "general", "cctv", "manual"])
    || !member(value.analysisEligibility, ["eligible", "ineligible", "unknown"])
    || !member(value.targetScope, ["assigned_study_place", "unresolved"])) return invalid("capture");
  if (value.analysisSlotId !== null && value.analysisScheduleVersion === null) return invalid("capture.analysisSlotId");
  if (!(value.clockUncertaintyMs === null || (typeof value.clockUncertaintyMs === "number" && Number.isFinite(value.clockUncertaintyMs)
    && value.clockUncertaintyMs >= 0 && value.clockUncertaintyMs <= Number.MAX_SAFE_INTEGER))) return invalid("capture.clockUncertaintyMs");
  if ((value.clockSyncId === null) !== (value.clockUncertaintyMs === null)) return invalid("capture.clockSyncId");
  if (value.imageRef !== null && !isEvidencePointer(value.imageRef)) return invalid("capture.imageRef");
  const capture = value as unknown as CaptureSubmission;
  return { ok: true, value: { ...capture, imageRef: capture.imageRef === null ? null : { ...capture.imageRef } } };
}

/** Structural validation only; calling this is not an identity, device or clock attestation. */
export function validateStoredCapture(value: unknown): ServiceValidation<StoredCapture> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, ["submission", "receivedAt", "associationStatus", "assignmentRevision", "timeTrust"]))
    return invalid("storedCapture");
  const capture = validateCaptureSubmission(value.submission);
  if (!capture.ok) return capture;
  if (!isServiceInstant(value.receivedAt)) return invalid("storedCapture.receivedAt", "invalid_time");
  if (!member(value.associationStatus, ["matched", "outside_session", "unresolved"]) || !nullableVersion(value.assignmentRevision)
    || !member(value.timeTrust, ["verified", "unverified", "quarantined"])) return invalid("storedCapture");
  if (value.associationStatus === "matched" && (capture.value.sessionId === null || value.assignmentRevision === null))
    return invalid("storedCapture.associationStatus");
  if (value.associationStatus === "outside_session" && capture.value.sessionId !== null) return invalid("storedCapture.associationStatus");
  if (value.associationStatus === "unresolved" && value.assignmentRevision !== null) return invalid("storedCapture.assignmentRevision");
  if (value.timeTrust === "verified" && (capture.value.clockSyncId === null || capture.value.clockUncertaintyMs === null))
    return invalid("storedCapture.timeTrust");
  return { ok: true, value: { submission: capture.value, receivedAt: value.receivedAt,
    associationStatus: value.associationStatus as StoredCapture["associationStatus"], assignmentRevision: value.assignmentRevision,
    timeTrust: value.timeTrust as StoredCapture["timeTrust"] } };
}

function isHeadDirection(value: unknown): value is HeadDirection {
  return isServiceRecord(value) && hasServiceKeys(value, ["horizontal", "vertical"])
    && member(value.horizontal, ["left", "center", "right", "unknown"]) && member(value.vertical, ["up", "level", "down", "unknown"]);
}
function isVisibility(value: unknown): value is FocusVisibility {
  const keys = ["eyes", "face", "hands", "book"] as const;
  return isServiceRecord(value) && hasServiceKeys(value, keys)
    && keys.every((key) => member(value[key], ["visible", "occluded", "out_of_frame", "unknown"]));
}
export function validateFocusObservation(value: unknown): ServiceValidation<FocusObservation> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, focusKeys) || value.schemaVersion !== 1 || !isServiceId(value.captureId)
    || !member(value.status, ["success", "failed", "not_run", "incompatible"])) return invalid("focus");
  if (!(value.model === null || isModelProvenance(value.model)) || !nullableVersion(value.labelSchemaVersion)
    || !nullableVersion(value.calibrationVersion) || !(value.reason === null || member(value.reason, focusReasons))) return invalid("focus.provenance");
  if (value.status === "success") {
    if (value.model === null || value.labelSchemaVersion === null || !member(value.studyVisualSupport, ["yes", "no", "unknown"])
      || !nullableProbability(value.rawScore) || !nullableProbability(value.calibratedScore) || !nullableProbability(value.knownProbability)
      || !isHeadDirection(value.headDirection) || !member(value.gazeDirection, ["front", "down", "left", "right", "up", "unknown"])
      || !isVisibility(value.visibility)) return invalid("focus.success");
    if (value.calibratedScore !== null && value.calibrationVersion === null) return invalid("focus.calibrationVersion");
    if (value.studyVisualSupport === "unknown" && value.reason === null) return invalid("focus.reason");
    if (value.visibility.eyes !== "visible" && value.gazeDirection !== "unknown") return invalid("focus.gazeDirection");
    if (value.visibility.face !== "visible" && (value.headDirection.horizontal !== "unknown" || value.headDirection.vertical !== "unknown"))
      return invalid("focus.headDirection");
  } else {
    // Not run, failed and incompatible are distinct states and have no usable predictions.
    if (value.reason === null || value.studyVisualSupport !== null || value.rawScore !== null || value.calibratedScore !== null
      || value.knownProbability !== null || value.headDirection !== null || value.gazeDirection !== null || value.visibility !== null)
      return invalid("focus.unavailable");
  }
  const focus = value as unknown as FocusObservation;
  return { ok: true, value: { ...focus, model: focus.model === null ? null : { ...focus.model },
    headDirection: focus.headDirection === null ? null : { ...focus.headDirection }, visibility: focus.visibility === null ? null : { ...focus.visibility } } };
}

export function validateObservationSubmission(value: unknown): ServiceValidation<ObservationSubmission> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, observationKeys) || value.schemaVersion !== 1) return invalid("observation");
  if (!isServiceId(value.observationId) || !isServiceId(value.captureId)) return invalid("observation.identity", "invalid_id");
  if (!count(value.analysisRevision) || value.analysisRevision === 0) return invalid("observation.analysisRevision");
  if (!isServiceInstant(value.analyzedAt)) return invalid("observation.analyzedAt", "invalid_time");
  if (!isModelProvenance(value.model) || !member(value.inferenceStatus, ["success", "failed", "skipped"])) return invalid("observation.model");
  if (value.inferenceStatus === "success") {
    if (!isFiveFactorObservation(value.factors) || value.failureReason !== null) return invalid("observation.factors");
  } else if (value.factors !== null || !member(value.failureReason, failureReasons)) return invalid("observation.failureReason");
  let focus: FocusObservation | null = null;
  if (value.focus !== null) {
    const checkedFocus = validateFocusObservation(value.focus);
    if (!checkedFocus.ok) return checkedFocus;
    if (checkedFocus.value.captureId !== value.captureId) return invalid("observation.focus.captureId", "scope_mismatch");
    focus = checkedFocus.value;
  }
  const observation = value as unknown as ObservationSubmission;
  return { ok: true, value: { ...observation, model: { ...observation.model },
    factors: observation.factors === null ? null : { ...observation.factors }, focus } };
}
/** Structural validation only. The server's model allow-list decides compatibility. */
export function validateObservationRevision(value: unknown): ServiceValidation<ObservationRevision> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, ["submission", "receivedAt", "compatibility"])) return invalid("observationRevision");
  const checked = validateObservationSubmission(value.submission);
  if (!checked.ok) return checked;
  if (!isServiceInstant(value.receivedAt)) return invalid("observationRevision.receivedAt", "invalid_time");
  if (!member(value.compatibility, ["compatible", "unverified", "incompatible"])) return invalid("observationRevision.compatibility");
  return { ok: true, value: { submission: checked.value, receivedAt: value.receivedAt,
    compatibility: value.compatibility as ObservationRevision["compatibility"] } };
}
