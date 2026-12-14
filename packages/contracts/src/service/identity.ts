/** Service identities are separate from the vision experiment contract. IDs are opaque. */
export type ServiceRole = "student" | "teacher" | "facility_admin";
export type AccountStatus = "active" | "disabled";
export type StudentStatus = "active" | "inactive";
export interface EffectivePeriod {
  readonly validFrom: string;
  /** Exclusive end; null means not yet ended. */
  readonly validUntil: string | null;
}
export interface ServiceAccount { readonly accountId: string; readonly status: AccountStatus }
export interface ServiceFacility { readonly facilityId: string; readonly status: "active" | "disabled" }
export interface StudentProfile {
  readonly studentId: string;
  readonly facilityId: string;
  readonly displayName: string;
  readonly status: StudentStatus;
}
export interface FacilityMembership extends EffectivePeriod {
  readonly membershipId: string;
  readonly accountId: string;
  readonly facilityId: string;
  readonly role: ServiceRole;
  /** Student roles bind one profile. Other roles must use null. */
  readonly studentId: string | null;
}
export interface TeacherAssignment extends EffectivePeriod {
  readonly assignmentId: string;
  readonly teacherAccountId: string;
  readonly facilityId: string;
  readonly studentId: string;
}
export interface ServiceAuthSession {
  /** Internal record ID, never a bearer credential. */
  readonly sessionId: string;
  readonly accountId: string;
  readonly issuedAt: string;
  readonly expiresAt: string;
  readonly revokedAt: string | null;
}
export interface IdentityDirectory {
  readonly schemaVersion: 1;
  readonly directoryVersion: string;
  readonly accounts: readonly ServiceAccount[];
  readonly facilities: readonly ServiceFacility[];
  readonly students: readonly StudentProfile[];
  readonly memberships: readonly FacilityMembership[];
  readonly teacherAssignments: readonly TeacherAssignment[];
}
export type ServiceContractIssueCode =
  | "invalid_shape" | "invalid_id" | "invalid_enum" | "invalid_time"
  | "invalid_period" | "duplicate_id" | "missing_reference"
  | "scope_mismatch" | "overlapping_binding" | "snapshot_mismatch"
  | "invalid_pagination" | "duplicate_student";
export interface ServiceContractIssue { readonly code: ServiceContractIssueCode; readonly path: string }
export type ServiceValidation<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly issues: readonly ServiceContractIssue[] };

export function isServiceRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
export function hasServiceKeys(value: Record<string, unknown>, keys: readonly string[]): boolean {
  return Object.keys(value).length === keys.length && keys.every((key) => Object.hasOwn(value, key));
}
export function isServiceId(value: unknown): value is string {
  return typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(value);
}
/** Canonical UTC milliseconds prevent lexical ordering of different offset representations. */
export function isServiceInstant(value: unknown): value is string {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/.test(value)) return false;
  const time = Date.parse(value);
  return Number.isFinite(time) && new Date(time).toISOString() === value;
}
export function isEffectivePeriod(value: unknown): value is EffectivePeriod {
  return isServiceRecord(value) && isServiceInstant(value.validFrom)
    && (value.validUntil === null || (isServiceInstant(value.validUntil) && value.validFrom < value.validUntil));
}
export function isEffectiveAt(period: EffectivePeriod, instant: string): boolean {
  return isEffectivePeriod(period) && isServiceInstant(instant)
    && period.validFrom <= instant && (period.validUntil === null || instant < period.validUntil);
}
function overlaps(a: EffectivePeriod, b: EffectivePeriod): boolean {
  return (a.validUntil === null || b.validFrom < a.validUntil)
    && (b.validUntil === null || a.validFrom < b.validUntil);
}
function isName(value: unknown): value is string {
  return typeof value === "string" && value.trim().length > 0 && value.length <= 200 && ![...value].some((character) => character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127);
}
export function isStudentProfile(value: unknown): value is StudentProfile {
  return isServiceRecord(value) && hasServiceKeys(value, ["studentId", "facilityId", "displayName", "status"])
    && isServiceId(value.studentId) && isServiceId(value.facilityId) && isName(value.displayName)
    && (value.status === "active" || value.status === "inactive");
}
function isAccount(value: unknown): value is ServiceAccount {
  return isServiceRecord(value) && hasServiceKeys(value, ["accountId", "status"])
    && isServiceId(value.accountId) && (value.status === "active" || value.status === "disabled");
}
function isFacility(value: unknown): value is ServiceFacility {
  return isServiceRecord(value) && hasServiceKeys(value, ["facilityId", "status"])
    && isServiceId(value.facilityId) && (value.status === "active" || value.status === "disabled");
}
function isMembership(value: unknown): value is FacilityMembership {
  return isServiceRecord(value)
    && hasServiceKeys(value, ["membershipId", "accountId", "facilityId", "role", "studentId", "validFrom", "validUntil"])
    && isServiceId(value.membershipId) && isServiceId(value.accountId) && isServiceId(value.facilityId)
    && (value.role === "student" || value.role === "teacher" || value.role === "facility_admin")
    && (value.role === "student" ? isServiceId(value.studentId) : value.studentId === null)
    && isEffectivePeriod(value);
}
function isAssignment(value: unknown): value is TeacherAssignment {
  return isServiceRecord(value)
    && hasServiceKeys(value, ["assignmentId", "teacherAccountId", "facilityId", "studentId", "validFrom", "validUntil"])
    && isServiceId(value.assignmentId) && isServiceId(value.teacherAccountId)
    && isServiceId(value.facilityId) && isServiceId(value.studentId) && isEffectivePeriod(value);
}
export function validateServiceAuthSession(value: unknown): ServiceValidation<ServiceAuthSession> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, ["sessionId", "accountId", "issuedAt", "expiresAt", "revokedAt"]))
    return { ok: false, issues: [{ code: "invalid_shape", path: "session" }] };
  if (!isServiceId(value.sessionId) || !isServiceId(value.accountId))
    return { ok: false, issues: [{ code: "invalid_id", path: "session" }] };
  if (!isServiceInstant(value.issuedAt) || !isServiceInstant(value.expiresAt)
    || (value.revokedAt !== null && !isServiceInstant(value.revokedAt)))
    return { ok: false, issues: [{ code: "invalid_time", path: "session" }] };
  if (value.issuedAt >= value.expiresAt || (value.revokedAt !== null && value.revokedAt < value.issuedAt))
    return { ok: false, issues: [{ code: "invalid_period", path: "session" }] };
  return { ok: true, value: { sessionId: value.sessionId, accountId: value.accountId, issuedAt: value.issuedAt,
    expiresAt: value.expiresAt, revokedAt: value.revokedAt } };
}

/** Validate authoritative records, not role/facility claims from browser requests. */
export function validateIdentityDirectory(value: unknown): ServiceValidation<IdentityDirectory> {
  if (!isServiceRecord(value)
    || !hasServiceKeys(value, ["schemaVersion", "directoryVersion", "accounts", "facilities", "students", "memberships", "teacherAssignments"])
    || value.schemaVersion !== 1 || !isServiceId(value.directoryVersion))
    return { ok: false, issues: [{ code: "invalid_shape", path: "directory" }] };
  const issues: ServiceContractIssue[] = [];
  const groups = [
    ["accounts", isAccount, "accountId"], ["facilities", isFacility, "facilityId"],
    ["students", isStudentProfile, "studentId"], ["memberships", isMembership, "membershipId"],
    ["teacherAssignments", isAssignment, "assignmentId"],
  ] as const;
  for (const [field, validator, idKey] of groups) {
    const rows = value[field];
    if (!Array.isArray(rows)) { issues.push({ code: "invalid_shape", path: field }); continue; }
    const seen = new Set<string>();
    for (const [i, row] of rows.entries()) {
      if (!validator(row)) { issues.push({ code: "invalid_shape", path: `${field}[${i}]` }); continue; }
      const id = (row as unknown as Record<string, string>)[idKey]!;
      if (seen.has(id)) issues.push({ code: "duplicate_id", path: `${field}[${i}].${idKey}` });
      seen.add(id);
    }
  }
  if (issues.length) return { ok: false, issues };
  const directory = value as unknown as IdentityDirectory;
  const accounts = new Set(directory.accounts.map((row) => row.accountId));
  const facilities = new Set(directory.facilities.map((row) => row.facilityId));
  const students = new Map(directory.students.map((row) => [row.studentId, row]));
  for (const [i, student] of directory.students.entries()) {
    if (!facilities.has(student.facilityId)) issues.push({ code: "missing_reference", path: `students[${i}].facilityId` });
  }
  for (const [i, membership] of directory.memberships.entries()) {
    const path = `memberships[${i}]`;
    if (!accounts.has(membership.accountId) || !facilities.has(membership.facilityId)) issues.push({ code: "missing_reference", path });
    if (membership.role === "student") {
      const student = students.get(membership.studentId!);
      if (!student) issues.push({ code: "missing_reference", path: `${path}.studentId` });
      else if (student.facilityId !== membership.facilityId) issues.push({ code: "scope_mismatch", path });
    }
    for (const other of directory.memberships.slice(0, i)) {
      if (other.facilityId !== membership.facilityId || !overlaps(other, membership)) continue;
      const sameRoleBinding = other.accountId === membership.accountId && other.role === membership.role;
      const sameStudentBinding = other.role === "student" && membership.role === "student" && other.studentId === membership.studentId;
      if (sameRoleBinding || sameStudentBinding) issues.push({ code: "overlapping_binding", path });
    }
  }
  for (const [i, assignment] of directory.teacherAssignments.entries()) {
    const path = `teacherAssignments[${i}]`;
    const student = students.get(assignment.studentId);
    if (!accounts.has(assignment.teacherAccountId) || !student || !facilities.has(assignment.facilityId))
      issues.push({ code: "missing_reference", path });
    else if (student.facilityId !== assignment.facilityId) issues.push({ code: "scope_mismatch", path });
    // An assignment alone never grants a role. Runtime access also checks membership at request time.
    if (!directory.memberships.some((m) => m.role === "teacher" && m.accountId === assignment.teacherAccountId
      && m.facilityId === assignment.facilityId && overlaps(m, assignment)))
      issues.push({ code: "missing_reference", path: `${path}.teacherMembership` });
    for (const other of directory.teacherAssignments.slice(0, i)) {
      if (other.teacherAccountId === assignment.teacherAccountId && other.studentId === assignment.studentId
        && other.facilityId === assignment.facilityId && overlaps(other, assignment))
        issues.push({ code: "overlapping_binding", path });
    }
  }
  if (issues.length) return { ok: false, issues };
  return { ok: true, value: {
    schemaVersion: 1, directoryVersion: directory.directoryVersion,
    accounts: directory.accounts.map((row) => ({ ...row })), facilities: directory.facilities.map((row) => ({ ...row })),
    students: directory.students.map((row) => ({ ...row })), memberships: directory.memberships.map((row) => ({ ...row })),
    teacherAssignments: directory.teacherAssignments.map((row) => ({ ...row })),
  } };
}
export interface StudentAssociationSnapshot {
  readonly directoryVersion: string;
  readonly capturedAt: string;
  readonly facilityId: string;
  readonly accountId: string;
  readonly studentId: string;
  readonly membershipId: string;
}
export type StudentAssociationResult =
  | { readonly status: "matched"; readonly association: StudentAssociationSnapshot }
  | { readonly status: "unresolved"; readonly reason: "invalid_input" | "no_binding" | "ambiguous_binding" };
/** Capture-time attribution is not present-day access permission. Persist the returned attribution with the capture. */
export function resolveStudentAssociation(directoryInput: unknown, input: unknown): StudentAssociationResult {
  const checked = validateIdentityDirectory(directoryInput);
  if (!checked.ok || !isServiceRecord(input) || !hasServiceKeys(input, ["facilityId", "accountId", "capturedAt"])
    || !isServiceId(input.facilityId) || !isServiceId(input.accountId) || !isServiceInstant(input.capturedAt))
    return { status: "unresolved", reason: "invalid_input" };
  const capturedAt = input.capturedAt;
  const matching = checked.value.memberships.filter((m) => m.role === "student" && m.accountId === input.accountId
    && m.facilityId === input.facilityId && isEffectiveAt(m, capturedAt));
  if (matching.length !== 1) return { status: "unresolved", reason: matching.length ? "ambiguous_binding" : "no_binding" };
  const binding = matching[0]!;
  return { status: "matched", association: { directoryVersion: checked.value.directoryVersion, capturedAt,
    facilityId: binding.facilityId, accountId: binding.accountId, studentId: binding.studentId!, membershipId: binding.membershipId } };
}
