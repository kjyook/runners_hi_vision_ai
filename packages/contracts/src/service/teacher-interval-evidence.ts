import { hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord, type ServiceValidation } from "./identity.js";
import { isObservationHash } from "./observation.js";

/** Successful sparse interval assets for pre-report teacher observations, independent of frozen reports. */
export interface TeacherIntervalEvidenceTarget {
  readonly facilityId: string; readonly serviceDate: string; readonly studentId: string;
}
export interface TeacherIntervalEvidenceRef {
  readonly assetId: string; readonly evidenceId: string; readonly contentHash: string;
  readonly capturedAt: string; readonly expiresAt: string;
}
export interface TeacherIntervalEvidenceList {
  readonly schemaVersion: 1; readonly status: "available"; readonly target: TeacherIntervalEvidenceTarget;
  readonly directoryVersion: string; readonly refs: readonly TeacherIntervalEvidenceRef[];
}
export const TEACHER_INTERVAL_EVIDENCE_ROOT = "/api/interval-evidence";
export const TEACHER_INTERVAL_EVIDENCE_PROOF_HEADER = "X-RHV-Directory-Version";
const exact = (v: unknown, fields: readonly string[]): v is Record<string, unknown> => isServiceRecord(v) && hasServiceKeys(v, fields);
function snapshot(input: unknown, depth = 0, budget = { nodes: 0 }): unknown {
  if (++budget.nodes > 128 || depth > 6) throw new Error("invalid_teacher_interval_evidence");
  if (input === null || typeof input === "boolean" || typeof input === "number" && Number.isFinite(input)) return input;
  if (typeof input === "string" && input.length <= 512) return input;
  if (typeof input !== "object" || input === null) throw new Error("invalid_teacher_interval_evidence");
  const prototype = Object.getPrototypeOf(input), names = Reflect.ownKeys(input);
  if (Array.isArray(input)) {
    if (prototype !== Array.prototype || input.length > 3 || names.length !== input.length + 1) throw new Error("invalid_teacher_interval_evidence");
    return Object.freeze(Array.from({ length: input.length }, (_, i) => {
      const d = Object.getOwnPropertyDescriptor(input, String(i));
      if (!d?.enumerable || !("value" in d)) throw new Error("invalid_teacher_interval_evidence");
      return snapshot(d.value, depth + 1, budget);
    }));
  }
  if (prototype !== Object.prototype && prototype !== null || names.length > 16) throw new Error("invalid_teacher_interval_evidence");
  const out: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
  for (const name of names) {
    const d = Object.getOwnPropertyDescriptor(input, name);
    if (typeof name !== "string" || !d?.enumerable || !("value" in d)) throw new Error("invalid_teacher_interval_evidence");
    out[name] = snapshot(d.value, depth + 1, budget);
  }
  return Object.freeze({ ...out });
}
const target = (v: unknown): v is TeacherIntervalEvidenceTarget => exact(v, ["facilityId", "serviceDate", "studentId"])
  && isServiceId(v.facilityId) && isServiceId(v.studentId) && typeof v.serviceDate === "string"
  && /^\d{4}-\d{2}-\d{2}$/.test(v.serviceDate) && isServiceInstant(v.serviceDate + "T00:00:00.000Z");
const directory = (v: unknown): v is string => typeof v === "string" && /^directory-v[1-9][0-9]{0,15}$/.test(v)
  && Number.isSafeInteger(Number(v.slice(11)));
function ref(v: unknown): v is TeacherIntervalEvidenceRef {
  return exact(v, ["assetId", "evidenceId", "contentHash", "capturedAt", "expiresAt"])
    && isServiceId(v.assetId) && isServiceId(v.evidenceId) && isObservationHash(v.contentHash)
    && isServiceInstant(v.capturedAt) && isServiceInstant(v.expiresAt) && v.expiresAt > v.capturedAt;
}
function checked<T>(raw: unknown, valid: (v: unknown) => boolean): ServiceValidation<T> {
  try { const value = snapshot(raw); if (valid(value)) return { ok: true, value: value as T }; } catch { /* fail closed */ }
  return { ok: false, issues: [{ code: "invalid_shape", path: "teacherIntervalEvidence" }] };
}
export const validateTeacherIntervalEvidenceTarget = (raw: unknown): ServiceValidation<TeacherIntervalEvidenceTarget> => checked(raw, target);
export const validateTeacherIntervalEvidenceRef = (raw: unknown): ServiceValidation<TeacherIntervalEvidenceRef> => checked(raw, ref);
export function validateTeacherIntervalEvidenceList(raw: unknown): ServiceValidation<TeacherIntervalEvidenceList> {
  return checked(raw, v => exact(v, ["schemaVersion", "status", "target", "directoryVersion", "refs"])
    && v.schemaVersion === 1 && v.status === "available" && target(v.target) && directory(v.directoryVersion)
    && Array.isArray(v.refs) && v.refs.length <= 3 && v.refs.every(ref)
    && new Set(v.refs.map(r => r.assetId)).size === v.refs.length
    && new Set(v.refs.map(r => r.evidenceId + ":" + r.contentHash)).size === v.refs.length);
}
export function teacherIntervalEvidenceListPath(input: TeacherIntervalEvidenceTarget): string {
  const result = validateTeacherIntervalEvidenceTarget(input); if (!result.ok) throw new Error("invalid_teacher_interval_evidence");
  const t = result.value;
  return `${TEACHER_INTERVAL_EVIDENCE_ROOT}/${encodeURIComponent(t.facilityId)}/${t.serviceDate}/students/${encodeURIComponent(t.studentId)}`;
}
export function teacherIntervalEvidenceAssetPath(target: TeacherIntervalEvidenceTarget, input: TeacherIntervalEvidenceRef): string {
  const result = validateTeacherIntervalEvidenceRef(input); if (!result.ok) throw new Error("invalid_teacher_interval_evidence");
  const r = result.value;
  return teacherIntervalEvidenceListPath(target) + `/assets/${encodeURIComponent(r.assetId)}?evidenceId=${encodeURIComponent(r.evidenceId)}&contentHash=${r.contentHash}`;
}
