import { hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord, type ServiceValidation } from "./identity.js";
import { boundedReportHash, type BoundedReportTarget } from "./bounded-report.js";
import { validateTeacherIntervalEvidenceList, validateTeacherIntervalEvidenceRef, type TeacherIntervalEvidenceRef } from "./teacher-interval-evidence.js";

/** The exact persisted immutable report target, including its facility manifest revision. Not an authority token. */
export type ReportIntervalEvidenceTarget = BoundedReportTarget;
export interface ReportIntervalEvidenceList {
  readonly schemaVersion: 1; readonly status: "available"; readonly target: ReportIntervalEvidenceTarget;
  readonly directoryVersion: string; readonly refs: readonly TeacherIntervalEvidenceRef[];
}
const exact = (v: unknown, keys: readonly string[]): v is Record<string, unknown> => isServiceRecord(v) && hasServiceKeys(v, keys);
function snapshot(input: unknown, depth = 0, budget = { nodes: 0 }): unknown {
  if (++budget.nodes > 128 || depth > 6) throw new Error("invalid_report_interval_evidence");
  if (input === null || typeof input === "boolean" || typeof input === "number" && Number.isFinite(input)) return input;
  if (typeof input === "string" && input.length <= 512) return input;
  if (typeof input !== "object" || input === null) throw new Error("invalid_report_interval_evidence");
  const prototype = Object.getPrototypeOf(input), names = Reflect.ownKeys(input);
  if (Array.isArray(input)) {
    if (prototype !== Array.prototype || input.length > 3 || names.length !== input.length + 1) throw new Error("invalid_report_interval_evidence");
    return Object.freeze(Array.from({ length: input.length }, (_, i) => {
      const d = Object.getOwnPropertyDescriptor(input, String(i));
      if (!d?.enumerable || !("value" in d)) throw new Error("invalid_report_interval_evidence");
      return snapshot(d.value, depth + 1, budget);
    }));
  }
  if (prototype !== Object.prototype && prototype !== null || names.length > 16) throw new Error("invalid_report_interval_evidence");
  const out: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
  for (const name of names) {
    const d = Object.getOwnPropertyDescriptor(input, name);
    if (typeof name !== "string" || !d?.enumerable || !("value" in d)) throw new Error("invalid_report_interval_evidence");
    out[name] = snapshot(d.value, depth + 1, budget);
  }
  return Object.freeze({ ...out });
}
function target(v: unknown): v is ReportIntervalEvidenceTarget {
  return exact(v, ["facilityId", "serviceDate", "facilityRevision", "studentId", "reportId", "revision"])
    && isServiceId(v.facilityId) && isServiceId(v.studentId) && typeof v.serviceDate === "string"
    && /^\d{4}-\d{2}-\d{2}$/.test(v.serviceDate) && isServiceInstant(v.serviceDate + "T00:00:00.000Z")
    && Number.isSafeInteger(v.facilityRevision) && (v.facilityRevision as number) > 0
    && Number.isSafeInteger(v.revision) && (v.revision as number) > 0
    && v.reportId === "student-report-" + boundedReportHash([v.facilityId, v.serviceDate, v.studentId]);
}
function checked<T>(raw: unknown, valid: (v: unknown) => boolean): ServiceValidation<T> {
  try { const value = snapshot(raw); if (valid(value)) return { ok: true, value: value as T }; } catch { /* fail closed */ }
  return { ok: false, issues: [{ code: "invalid_shape", path: "reportIntervalEvidence" }] };
}
export const validateReportIntervalEvidenceTarget = (raw: unknown): ServiceValidation<ReportIntervalEvidenceTarget> => checked(raw, target);
export function validateReportIntervalEvidenceList(raw: unknown): ServiceValidation<ReportIntervalEvidenceList> {
  return checked(raw, v => {
    if (!exact(v, ["schemaVersion", "status", "target", "directoryVersion", "refs"]) || !target(v.target)) return false;
    // Ref bounds, duplicate detection, first-server expiry and directory proof have one shared meaning.
    const t = v.target;
    return validateTeacherIntervalEvidenceList({ ...v, target: { facilityId: t.facilityId, serviceDate: t.serviceDate, studentId: t.studentId } }).ok;
  });
}
function base(input: ReportIntervalEvidenceTarget): { readonly target: ReportIntervalEvidenceTarget; readonly path: string } {
  const result = validateReportIntervalEvidenceTarget(input); if (!result.ok) throw new Error("invalid_report_interval_evidence");
  const t = result.value;
  return { target: t, path: `/api/reports/${encodeURIComponent(t.facilityId)}/${t.serviceDate}/students/${encodeURIComponent(t.studentId)}/${encodeURIComponent(t.reportId)}/revisions/${t.revision}/evidence` };
}
export function reportIntervalEvidenceListPath(input: ReportIntervalEvidenceTarget): string {
  const { target, path } = base(input); return path + `?facilityRevision=${target.facilityRevision}`;
}
export function reportIntervalEvidenceAssetPath(input: ReportIntervalEvidenceTarget, raw: TeacherIntervalEvidenceRef): string {
  const { target, path } = base(input), ref = validateTeacherIntervalEvidenceRef(raw);
  if (!ref.ok) throw new Error("invalid_report_interval_evidence");
  return path + `/assets/${encodeURIComponent(ref.value.assetId)}?facilityRevision=${target.facilityRevision}&evidenceId=${encodeURIComponent(ref.value.evidenceId)}&contentHash=${ref.value.contentHash}`;
}
