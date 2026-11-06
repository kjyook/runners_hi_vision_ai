import {
  isServiceId, isServiceInstant, isServiceRecord, type ServiceValidation,
} from "./identity.js";
import type { DayFacts, ReportRevision, StudyPeriod } from "./study-read-models.js";

export interface ReportConfirmationTarget extends Pick<ReportRevision, "reportId" | "revision"> {
  readonly facilityId: StudyPeriod["facilityId"];
  readonly studentId: DayFacts["studentId"];
}

/** A server record for one account and one immutable student report revision. */
export interface ReportConfirmation {
  readonly schemaVersion: 1;
  readonly confirmationId: string;
  readonly target: ReportConfirmationTarget;
  readonly confirmedByAccountId: string;
  readonly confirmedAt: string;
}

export type ReportConfirmationState =
  | { readonly status: "confirmed"; readonly confirmation: ReportConfirmation }
  | { readonly status: "unconfirmed" }
  | { readonly status: "target_not_found" };

/** Capture only the expected enumerable data fields before inspecting their values. */
function snapshotRecord(input: unknown, keys: readonly string[]): Record<string, unknown> | null {
  try {
    if (!isServiceRecord(input)) return null;
    const prototype = Object.getPrototypeOf(input);
    if (prototype !== Object.prototype && prototype !== null) return null;
    const descriptors = Object.getOwnPropertyDescriptors(input);
    if (Reflect.ownKeys(descriptors).length !== keys.length) return null;

    const snapshot: Record<string, unknown> = {};
    for (const key of keys) {
      if (!Object.hasOwn(descriptors, key)) return null;
      const field = descriptors[key];
      if (!field?.enumerable || !Object.hasOwn(field, "value")) return null;
      snapshot[key] = field.value;
    }
    return snapshot;
  } catch {
    return null;
  }
}

export function validateReportConfirmationTarget(input: unknown): ServiceValidation<ReportConfirmationTarget> {
  const value = snapshotRecord(input, ["facilityId", "studentId", "reportId", "revision"]);
  if (!value
    || !isServiceId(value.facilityId) || !isServiceId(value.studentId) || !isServiceId(value.reportId)
    || typeof value.revision !== "number" || !Number.isSafeInteger(value.revision) || value.revision < 1) {
    return { ok: false, issues: [{ code: "invalid_shape", path: "reportConfirmation.target" }] };
  }
  return {
    ok: true,
    value: { facilityId: value.facilityId, studentId: value.studentId, reportId: value.reportId, revision: value.revision },
  };
}

export function validateReportConfirmation(input: unknown): ServiceValidation<ReportConfirmation> {
  const value = snapshotRecord(input, ["schemaVersion", "confirmationId", "target", "confirmedByAccountId", "confirmedAt"]);
  if (!value
    || value.schemaVersion !== 1 || !isServiceId(value.confirmationId) || !isServiceId(value.confirmedByAccountId)) {
    return { ok: false, issues: [{ code: "invalid_shape", path: "reportConfirmation" }] };
  }
  if (!isServiceInstant(value.confirmedAt)) {
    return { ok: false, issues: [{ code: "invalid_time", path: "reportConfirmation.confirmedAt" }] };
  }
  const target = validateReportConfirmationTarget(value.target);
  if (!target.ok) return target;
  return {
    ok: true,
    value: { schemaVersion: 1, confirmationId: value.confirmationId, target: target.value,
      confirmedByAccountId: value.confirmedByAccountId, confirmedAt: value.confirmedAt },
  };
}
