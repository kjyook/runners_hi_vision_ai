import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceValidation,
} from "./identity.js";
import type { SessionEventKind } from "./study-session.js";

export interface StudyStudentScope { readonly facilityId: string; readonly studentId: string }
/** IDs are claims; only the server's current authenticated account/device binding authorizes them. */
export interface StudySessionQuery extends StudyStudentScope {
  readonly deviceId: string;
  readonly clientInstanceId: string;
}
export interface StudySessionCommand extends StudySessionQuery {
  readonly schemaVersion: 1;
  readonly commandId: string;
  readonly kind: SessionEventKind;
  /** Student-wide monotonic revision, including across ended/new sessions. */
  readonly expectedRevision: number;
  /** Null for start only. The server creates a new session ID. */
  readonly sessionId: string | null;
}
export interface StudySessionView {
  readonly sessionId: string;
  readonly deviceId: string;
  readonly writerInstanceId: string;
  readonly state: "active" | "paused" | "ended";
  readonly lastSequence: number;
  readonly startedAt: string;
  readonly updatedAt: string;
  readonly endedAt: string | null;
}
export interface StudySessionStateRecord extends StudyStudentScope {
  readonly schemaVersion: 1;
  readonly revision: number;
  readonly session: StudySessionView | null;
}
export interface StudySessionSnapshot extends StudySessionStateRecord {
  /** Read/commit time, never the client's click time or an inferred study duration. */
  readonly observedAt: string;
}
export interface StudyCommandReceipt {
  readonly commandId: string;
  readonly appliedRevision: number;
  readonly sessionId: string;
  readonly eventId: string;
}
/** A broker accepted the END command. The student session may still be open. */
export interface StudyEndAdmission {
  readonly status: "queued";
  readonly commandId: string;
}
export type StudyConflictReason = "revision_conflict" | "session_conflict" | "writer_conflict"
  | "invalid_transition" | "idempotency_conflict";
export type StudySessionFailure =
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" | "device_denied" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" };
export type StudySessionCommandResult =
  | ({ readonly status: "applied" | "duplicate"; readonly snapshot: StudySessionSnapshot } & StudyCommandReceipt)
  | { readonly status: "conflict"; readonly reason: StudyConflictReason; readonly snapshot: StudySessionSnapshot }
  | StudySessionFailure;
export type StudySessionReadResult = { readonly status: "ok"; readonly snapshot: StudySessionSnapshot } | StudySessionFailure;

const count = (x: unknown): x is number => typeof x === "number" && Number.isSafeInteger(x) && x >= 0;
const member = (x: unknown, values: readonly string[]): x is string => typeof x === "string" && values.includes(x);
function keys(x: unknown, names: readonly string[]): x is Record<string, unknown> {
  return isServiceRecord(x) && hasServiceKeys(x, names) && Reflect.ownKeys(x).length === names.length;
}
function invalid<T>(): ServiceValidation<T> { return { ok: false, issues: [{ code: "invalid_shape", path: "studySession" }] }; }
const queryKeys = ["facilityId", "studentId", "deviceId", "clientInstanceId"] as const;
function queryValues(x: Record<string, unknown>): boolean { return queryKeys.every((key) => isServiceId(x[key])); }
export function validateStudySessionQuery(x: unknown): ServiceValidation<StudySessionQuery> {
  return keys(x, queryKeys) && queryValues(x)
    ? { ok: true, value: { ...x } as unknown as StudySessionQuery } : invalid();
}
export function validateStudySessionCommand(x: unknown): ServiceValidation<StudySessionCommand> {
  if (!keys(x, [...queryKeys, "schemaVersion", "commandId", "kind", "expectedRevision", "sessionId"])
    || !queryValues(x) || x.schemaVersion !== 1 || !isServiceId(x.commandId) || !count(x.expectedRevision)
    || !member(x.kind, ["start", "pause", "resume", "end"])
    || (x.kind === "start" ? x.sessionId !== null : !isServiceId(x.sessionId))) return invalid();
  return { ok: true, value: { ...x } as unknown as StudySessionCommand };
}
export function validateStudySessionState(x: unknown): ServiceValidation<StudySessionStateRecord> {
  if (!keys(x, ["schemaVersion", "facilityId", "studentId", "revision", "session"])
    || x.schemaVersion !== 1 || !isServiceId(x.facilityId) || !isServiceId(x.studentId) || !count(x.revision)) return invalid();
  if (x.session === null) return x.revision === 0
    ? { ok: true, value: { ...x } as unknown as StudySessionStateRecord } : invalid();
  const s = x.session;
  if (!keys(s, ["sessionId", "deviceId", "writerInstanceId", "state", "lastSequence", "startedAt", "updatedAt", "endedAt"])
    || ![s.sessionId, s.deviceId, s.writerInstanceId].every(isServiceId)
    || !member(s.state, ["active", "paused", "ended"])
    || !count(s.lastSequence) || s.lastSequence === 0 || s.lastSequence > x.revision
    || !isServiceInstant(s.startedAt) || !isServiceInstant(s.updatedAt) || s.startedAt > s.updatedAt
    || (s.state === "ended" ? s.endedAt !== s.updatedAt : s.endedAt !== null)) return invalid();
  if ((s.lastSequence === 1 && (s.state !== "active" || s.startedAt !== s.updatedAt))
    || (s.state === "ended" && s.lastSequence < 2)) return invalid();
  return { ok: true, value: { ...x, session: { ...s } } as unknown as StudySessionStateRecord };
}
export function validateStudySessionSnapshot(x: unknown): ServiceValidation<StudySessionSnapshot> {
  if (!keys(x, ["schemaVersion", "facilityId", "studentId", "revision", "session", "observedAt"])
    || !isServiceInstant(x.observedAt)) return invalid();
  const checked = validateStudySessionState({ schemaVersion: x.schemaVersion, facilityId: x.facilityId,
    studentId: x.studentId, revision: x.revision, session: x.session });
  if (!checked.ok || (checked.value.session !== null && checked.value.session.updatedAt > x.observedAt)) return invalid();
  return { ok: true, value: { ...checked.value, observedAt: x.observedAt } };
}
export function validateStudyCommandReceipt(x: unknown): ServiceValidation<StudyCommandReceipt> {
  return keys(x, ["commandId", "appliedRevision", "sessionId", "eventId"])
    && [x.commandId, x.sessionId, x.eventId].every(isServiceId) && count(x.appliedRevision) && x.appliedRevision > 0
    ? { ok: true, value: { ...x } as unknown as StudyCommandReceipt } : invalid();
}
export function validateStudyEndAdmission(x: unknown): ServiceValidation<StudyEndAdmission> {
  return keys(x, ["status", "commandId"]) && x.status === "queued" && isServiceId(x.commandId)
    ? { ok: true, value: { status: "queued", commandId: x.commandId } } : invalid();
}
function failure(x: Record<string, unknown>): StudySessionFailure | null {
  if (!keys(x, ["status", "reason"])) return null;
  if (x.status === "rejected" && member(x.reason, ["invalid_payload", "unauthorized", "device_denied"]))
    return { status: "rejected", reason: x.reason as "invalid_payload" | "unauthorized" | "device_denied" };
  return x.status === "retryable_error" && x.reason === "dependency_failure"
    ? { status: "retryable_error", reason: "dependency_failure" } : null;
}
export function validateStudySessionReadResult(x: unknown): ServiceValidation<StudySessionReadResult> {
  if (!isServiceRecord(x)) return invalid();
  const f = failure(x); if (f) return { ok: true, value: f };
  if (!keys(x, ["status", "snapshot"]) || x.status !== "ok") return invalid();
  const s = validateStudySessionSnapshot(x.snapshot);
  return s.ok ? { ok: true, value: { status: "ok", snapshot: s.value } } : invalid();
}
export function validateStudySessionCommandResult(x: unknown): ServiceValidation<StudySessionCommandResult> {
  if (!isServiceRecord(x)) return invalid();
  const f = failure(x); if (f) return { ok: true, value: f };
  const s = validateStudySessionSnapshot(x.snapshot); if (!s.ok) return invalid();
  if (x.status === "conflict" && keys(x, ["status", "reason", "snapshot"])
    && member(x.reason, ["revision_conflict", "session_conflict", "writer_conflict", "invalid_transition", "idempotency_conflict"]))
    return { ok: true, value: { status: "conflict", reason: x.reason as StudyConflictReason, snapshot: s.value } };
  if (!keys(x, ["status", "commandId", "appliedRevision", "sessionId", "eventId", "snapshot"])
    || (x.status !== "applied" && x.status !== "duplicate")) return invalid();
  const receipt = validateStudyCommandReceipt({ commandId: x.commandId, appliedRevision: x.appliedRevision,
    sessionId: x.sessionId, eventId: x.eventId });
  if (!receipt.ok || receipt.value.appliedRevision > s.value.revision) return invalid();
  return { ok: true, value: { status: x.status, ...receipt.value, snapshot: s.value } };
}
