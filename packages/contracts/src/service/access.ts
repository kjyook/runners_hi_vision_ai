import {
  hasServiceKeys, isEffectiveAt, isServiceId, isServiceInstant, isServiceRecord,
  validateIdentityDirectory, validateServiceAuthSession,
  type IdentityDirectory, type ServiceAuthSession, type ServiceRole, type ServiceValidation,
} from "./identity.js";

export type ServiceAction = "roster.read" | "roster.manage" | "student.read"
  | "study.write" | "observation.write" | "report.read" | "evidence.read" | "review.write";
export const serviceRoleCapabilities: Readonly<Record<ServiceRole, readonly ServiceAction[]>> = Object.freeze({
  student: Object.freeze(["roster.read", "student.read", "study.write", "observation.write"] as const),
  teacher: Object.freeze(["roster.read", "student.read", "report.read", "evidence.read", "review.write"] as const),
  facility_admin: Object.freeze(["roster.read", "roster.manage", "student.read", "report.read", "evidence.read", "review.write"] as const),
});
export interface ServiceAccessRequest {
  readonly action: ServiceAction;
  readonly facilityId: string;
  /** Null is only valid for list/aggregate reads and roster management. */
  readonly studentId: string | null;
}
export type AccessScope =
  | { readonly kind: "facility"; readonly facilityId: string }
  | { readonly kind: "students"; readonly facilityId: string; readonly studentIds: readonly string[] };
export type AccessDenialReason = "untrusted_context" | "invalid_request" | "stale_context" | "unauthenticated"
  | "session_not_started" | "session_expired" | "session_revoked" | "account_disabled"
  | "facility_unavailable" | "forbidden" | "student_inactive";
export type ServiceAccessDecision =
  | { readonly allowed: true; readonly accountId: string; readonly directoryVersion: string; readonly scope: AccessScope }
  | { readonly allowed: false; readonly reason: AccessDenialReason };

declare const serverContextBrand: unique symbol;
export interface ServerAccessContext {
  readonly directoryVersion: string;
  readonly checkedAt: string;
  readonly [serverContextBrand]: true;
}
interface ContextState { readonly directory: IdentityDirectory; readonly session: ServiceAuthSession | null }
const authoritativeContexts = new WeakMap<object, ContextState>();

/**
 * SERVER ADAPTER ONLY: load current authoritative directory and a provider-verified session for EACH request.
 * This validates records; it does not authenticate a cookie/token and must never receive request.body identities.
 * The opaque handle cannot be JSON-deserialized or fabricated into an authenticated principal.
 * WI-02 must verify provider credentials, reload revocations and enforce the returned scope in every query.
 */
export function createServerAccessContext(
  serverRecords: unknown, checkedAt: string,
): ServiceValidation<ServerAccessContext> {
  if (!isServiceInstant(checkedAt) || !isServiceRecord(serverRecords)
    || !hasServiceKeys(serverRecords, ["directory", "session"]))
    return { ok: false, issues: [{ code: "invalid_shape", path: "serverRecords" }] };
  const directory = validateIdentityDirectory(serverRecords.directory);
  if (!directory.ok) return directory;
  let session: ServiceAuthSession | null = null;
  if (serverRecords.session !== null) {
    const checkedSession = validateServiceAuthSession(serverRecords.session);
    if (!checkedSession.ok) return checkedSession;
    session = checkedSession.value;
    if (!directory.value.accounts.some((account) => account.accountId === session?.accountId))
      return { ok: false, issues: [{ code: "missing_reference", path: "session.accountId" }] };
  }
  const handle = Object.freeze({ directoryVersion: directory.value.directoryVersion, checkedAt }) as ServerAccessContext;
  authoritativeContexts.set(handle, { directory: directory.value, session });
  return { ok: true, value: handle };
}
export function validateServiceAccessRequest(value: unknown): ServiceValidation<ServiceAccessRequest> {
  const actions: readonly string[] = ["roster.read", "roster.manage", "student.read", "study.write", "observation.write", "report.read", "evidence.read", "review.write"];
  if (!isServiceRecord(value) || !hasServiceKeys(value, ["action", "facilityId", "studentId"])
    || typeof value.action !== "string" || !actions.includes(value.action)
    || !isServiceId(value.facilityId) || !(value.studentId === null || isServiceId(value.studentId)))
    return { ok: false, issues: [{ code: "invalid_shape", path: "request" }] };
  if (value.studentId === null && !["roster.read", "roster.manage", "report.read"].includes(value.action))
    return { ok: false, issues: [{ code: "invalid_shape", path: "request.studentId" }] };
  return { ok: true, value: { action: value.action as ServiceAction, facilityId: value.facilityId, studentId: value.studentId } };
}

/** Pure policy evaluation. Resource handlers MUST constrain queries to scope, including aggregate reports. */
export function authorizeServiceAccess(context: unknown, requestInput: unknown, now: string): ServiceAccessDecision {
  if (!isServiceRecord(context)) return { allowed: false, reason: "untrusted_context" };
  const state = authoritativeContexts.get(context);
  if (!state) return { allowed: false, reason: "untrusted_context" };
  const checked = validateServiceAccessRequest(requestInput);
  if (!checked.ok || !isServiceInstant(now)) return { allowed: false, reason: "invalid_request" };
  // No default cache TTL. A caller must obtain a fresh authoritative snapshot at the supplied request time.
  if (context.checkedAt !== now) return { allowed: false, reason: "stale_context" };
  const { directory, session } = state;
  if (session === null) return { allowed: false, reason: "unauthenticated" };
  if (now < session.issuedAt) return { allowed: false, reason: "session_not_started" };
  if (session.revokedAt !== null && session.revokedAt <= now) return { allowed: false, reason: "session_revoked" };
  if (session.expiresAt <= now) return { allowed: false, reason: "session_expired" };
  if (directory.accounts.find((account) => account.accountId === session.accountId)?.status !== "active")
    return { allowed: false, reason: "account_disabled" };
  const request = checked.value;
  if (directory.facilities.find((facility) => facility.facilityId === request.facilityId)?.status !== "active")
    return { allowed: false, reason: "facility_unavailable" };
  const memberships = directory.memberships.filter((m) => m.accountId === session.accountId
    && m.facilityId === request.facilityId && isEffectiveAt(m, now)
    && serviceRoleCapabilities[m.role].includes(request.action));
  const student = request.studentId === null ? null : directory.students.find((s) => s.studentId === request.studentId && s.facilityId === request.facilityId);
  if (request.studentId !== null && !student) return { allowed: false, reason: "forbidden" };
  const allow = (scope: AccessScope): ServiceAccessDecision => ({ allowed: true, accountId: session.accountId,
    directoryVersion: directory.directoryVersion, scope });
  if (memberships.some((m) => m.role === "facility_admin"))
    return allow({ kind: "facility", facilityId: request.facilityId });
  const ids = new Set<string>();
  for (const membership of memberships) {
    if (membership.role === "teacher") {
      for (const assignment of directory.teacherAssignments) {
        if (assignment.teacherAccountId === session.accountId && assignment.facilityId === request.facilityId && isEffectiveAt(assignment, now))
          ids.add(assignment.studentId);
      }
    } else if (membership.role === "student" && membership.studentId !== null) {
      if (directory.students.find((s) => s.studentId === membership.studentId)?.status === "active") ids.add(membership.studentId);
    }
  }
  if (request.studentId !== null && !ids.has(request.studentId)) {
    const inactiveSelf = student?.status === "inactive" && memberships.some((m) => m.role === "student" && m.studentId === request.studentId);
    return { allowed: false, reason: inactiveSelf ? "student_inactive" : "forbidden" };
  }
  if (!memberships.length || (ids.size === 0 && !memberships.some((m) => m.role === "teacher")))
    return { allowed: false, reason: "forbidden" };
  return allow({ kind: "students", facilityId: request.facilityId,
    studentIds: request.studentId === null ? [...ids].sort() : [request.studentId] });
}

/**
 * Recheck temporal boundaries immediately before committing/returning after asynchronous work.
 * This does NOT refresh revocations or authorize a cached directory: the handler must still load
 * a fresh provider context for this request. The original freshness contract above is unchanged.
 */
export function revalidateServiceAccessTime(context: unknown, requestInput: unknown, now: string): ServiceAccessDecision {
  if (!isServiceRecord(context)) return { allowed: false, reason: "untrusted_context" };
  const state = authoritativeContexts.get(context);
  if (!state) return { allowed: false, reason: "untrusted_context" };
  if (!isServiceInstant(now) || !isServiceInstant(context.checkedAt) || now < context.checkedAt)
    return { allowed: false, reason: "invalid_request" };
  const current = Object.freeze({ directoryVersion: context.directoryVersion, checkedAt: now });
  authoritativeContexts.set(current, state);
  return authorizeServiceAccess(current, requestInput, now);
}
