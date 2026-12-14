import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord, isStudentProfile,
  type ServiceContractIssue, type ServiceValidation, type StudentProfile,
} from "./identity.js";

export interface RosterEntry extends StudentProfile { readonly teacherAccountIds: readonly string[] }
export interface RosterSnapshotIdentity {
  readonly facilityId: string;
  readonly snapshotId: string;
  readonly rosterVersion: string;
  /** Opaque server-generated key for the authorized query scope; not a bearer token. */
  readonly scopeKey: string;
  readonly effectiveAt: string;
  readonly generatedAt: string;
}
export interface ReadyRosterPage extends RosterSnapshotIdentity {
  readonly status: "ready";
  readonly totalCount: number;
  readonly offset: number;
  readonly limit: number;
  readonly nextOffset: number | null;
  readonly items: readonly RosterEntry[];
}
export type RosterUnavailableReason = "not_loaded" | "provider_error" | "permission_denied" | "snapshot_expired";
export interface UnavailableRoster {
  readonly status: "unavailable";
  readonly facilityId: string;
  readonly reason: RosterUnavailableReason;
}
export type RosterPageResponse = ReadyRosterPage | UnavailableRoster;
const identityKeys = ["facilityId", "snapshotId", "rosterVersion", "scopeKey", "effectiveAt", "generatedAt"] as const;
const pageKeys = ["status", ...identityKeys, "totalCount", "offset", "limit", "nextOffset", "items"] as const;
const unavailableReasons: readonly string[] = ["not_loaded", "provider_error", "permission_denied", "snapshot_expired"];
const safeCount = (value: unknown): value is number => typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
function isEntry(value: unknown): value is RosterEntry {
  return isServiceRecord(value) && hasServiceKeys(value, ["studentId", "facilityId", "displayName", "status", "teacherAccountIds"])
    && isStudentProfile({ studentId: value.studentId, facilityId: value.facilityId, displayName: value.displayName, status: value.status })
    && Array.isArray(value.teacherAccountIds) && Array.from(value.teacherAccountIds).every(isServiceId)
    && new Set(value.teacherAccountIds).size === value.teacherAccountIds.length;
}
export function validateRosterPage(value: unknown): ServiceValidation<RosterPageResponse> {
  if (!isServiceRecord(value)) return { ok: false, issues: [{ code: "invalid_shape", path: "roster" }] };
  if (value.status === "unavailable") {
    if (!hasServiceKeys(value, ["status", "facilityId", "reason"]) || !isServiceId(value.facilityId)
      || typeof value.reason !== "string" || !unavailableReasons.includes(value.reason))
      return { ok: false, issues: [{ code: "invalid_shape", path: "roster" }] };
    return { ok: true, value: { status: "unavailable", facilityId: value.facilityId, reason: value.reason as RosterUnavailableReason } };
  }
  if (value.status !== "ready" || !hasServiceKeys(value, pageKeys)
    || ![value.facilityId, value.snapshotId, value.rosterVersion, value.scopeKey].every(isServiceId)
    || !isServiceInstant(value.effectiveAt) || !isServiceInstant(value.generatedAt) || value.effectiveAt > value.generatedAt
    || !Array.isArray(value.items) || !Array.from(value.items).every(isEntry))
    return { ok: false, issues: [{ code: "invalid_shape", path: "roster" }] };
  if (!safeCount(value.totalCount) || !safeCount(value.offset) || !safeCount(value.limit) || value.limit === 0
    || value.offset > value.totalCount || value.items.length !== Math.min(value.limit, value.totalCount - value.offset)
    || !(value.nextOffset === null || safeCount(value.nextOffset)))
    return { ok: false, issues: [{ code: "invalid_pagination", path: "roster" }] };
  const expectedNext = value.offset + value.items.length < value.totalCount ? value.offset + value.items.length : null;
  if (value.nextOffset !== expectedNext)
    return { ok: false, issues: [{ code: "invalid_pagination", path: "roster.nextOffset" }] };
  const issues: ServiceContractIssue[] = [];
  const seen = new Set<string>();
  for (const [i, row] of value.items.entries()) {
    if (row.facilityId !== value.facilityId) issues.push({ code: "scope_mismatch", path: `roster.items[${i}]` });
    if (seen.has(row.studentId)) issues.push({ code: "duplicate_student", path: `roster.items[${i}]` });
    seen.add(row.studentId);
  }
  if (issues.length) return { ok: false, issues };
  const page = value as unknown as ReadyRosterPage;
  return { ok: true, value: { ...page, items: page.items.map((row) => ({ ...row, teacherAccountIds: [...row.teacherAccountIds] })) } };
}
export type AssembledRoster =
  | (RosterSnapshotIdentity & { readonly status: "ready"; readonly totalCount: number; readonly students: readonly RosterEntry[] })
  | { readonly status: "incomplete"; readonly nextOffset: number; readonly receivedCount: number }
  | UnavailableRoster
  | { readonly status: "invalid"; readonly issues: readonly ServiceContractIssue[] };

/** Never substitutes partial/unavailable pages with an empty successful roster. */
export function assembleRosterPages(inputs: readonly unknown[]): AssembledRoster {
  if (!Array.isArray(inputs)) return { status: "invalid", issues: [{ code: "invalid_shape", path: "pages" }] };
  if (!inputs.length) return { status: "incomplete", nextOffset: 0, receivedCount: 0 };
  const pages: ReadyRosterPage[] = [];
  for (const [i, input] of inputs.entries()) {
    const checked = validateRosterPage(input);
    if (!checked.ok) return { status: "invalid", issues: checked.issues.map((issue) => ({ ...issue, path: `pages[${i}].${issue.path}` })) };
    if (checked.value.status === "unavailable") {
      if (inputs.length === 1) return checked.value;
      return { status: "invalid", issues: [{ code: "snapshot_mismatch", path: `pages[${i}]` }] };
    }
    pages.push(checked.value);
  }
  const first = pages[0]!;
  let offset = 0;
  const seen = new Set<string>();
  const students: RosterEntry[] = [];
  for (const [i, page] of pages.entries()) {
    if (identityKeys.some((key) => page[key] !== first[key]) || page.totalCount !== first.totalCount || page.limit !== first.limit)
      return { status: "invalid", issues: [{ code: "snapshot_mismatch", path: `pages[${i}]` }] };
    if (page.offset !== offset || (i > 0 && offset === first.totalCount))
      return { status: "invalid", issues: [{ code: "invalid_pagination", path: `pages[${i}].offset` }] };
    for (const row of page.items) {
      if (seen.has(row.studentId)) return { status: "invalid", issues: [{ code: "duplicate_student", path: `pages[${i}].items` }] };
      seen.add(row.studentId); students.push(row);
    }
    offset += page.items.length;
  }
  if (offset !== first.totalCount) return { status: "incomplete", nextOffset: offset, receivedCount: offset };
  return { status: "ready", facilityId: first.facilityId, snapshotId: first.snapshotId, rosterVersion: first.rosterVersion,
    scopeKey: first.scopeKey, effectiveAt: first.effectiveAt, generatedAt: first.generatedAt, totalCount: first.totalCount, students };
}
