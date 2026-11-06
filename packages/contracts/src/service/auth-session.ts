import { hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord, type ServiceRole } from "./identity.js";

export interface LoginMembership {
  readonly membershipId: string; readonly facilityId: string; readonly facilityName: string;
  readonly role: ServiceRole; readonly studentId: string | null;
}
export interface LoginSessionView {
  readonly schemaVersion: 1; readonly accountId: string; readonly loginId: string;
  readonly authenticatedAt: string; readonly expiresAt: string; readonly memberships: readonly LoginMembership[];
}
export interface LoginCsrf { readonly headerName: string; readonly token: string }
export const loginIdPattern = /^[a-z0-9][a-z0-9._-]{2,63}$/;
export function parseLoginCsrf(value: unknown): LoginCsrf | null {
  return isServiceRecord(value) && hasServiceKeys(value, ["headerName", "token"])
    && value.headerName === "X-CSRF-TOKEN" && typeof value.token === "string"
    && value.token.length > 0 && value.token.length <= 4096 && /^[A-Za-z0-9_\-=]+$/.test(value.token)
    ? { headerName: value.headerName, token: value.token } : null;
}
export function parseLoginSession(value: unknown): LoginSessionView | null {
  if (!isServiceRecord(value) || !hasServiceKeys(value, ["schemaVersion", "accountId", "loginId", "authenticatedAt", "expiresAt", "memberships"])
    || value.schemaVersion !== 1 || !isServiceId(value.accountId) || typeof value.loginId !== "string" || !loginIdPattern.test(value.loginId)
    || !isServiceInstant(value.authenticatedAt) || !isServiceInstant(value.expiresAt) || value.authenticatedAt >= value.expiresAt
    || !Array.isArray(value.memberships) || value.memberships.length > 10000) return null;
  const memberships: LoginMembership[] = []; const ids = new Set<string>();
  for (const m of value.memberships) {
    if (!isServiceRecord(m) || !hasServiceKeys(m, ["membershipId", "facilityId", "facilityName", "role", "studentId"])
      || !isServiceId(m.membershipId) || ids.has(m.membershipId) || !isServiceId(m.facilityId)
      || typeof m.facilityName !== "string" || m.facilityName.trim().length === 0 || m.facilityName.length > 200
      || Array.from(m.facilityName).some((char) => char.charCodeAt(0) < 32 || char.charCodeAt(0) === 127)
      || !["student", "teacher", "facility_admin"].includes(String(m.role)) || typeof m.role !== "string"
      || (m.role === "student" ? !isServiceId(m.studentId) : m.studentId !== null)) return null;
    ids.add(m.membershipId);
    memberships.push({ membershipId: m.membershipId, facilityId: m.facilityId, facilityName: m.facilityName,
      role: m.role as ServiceRole, studentId: m.studentId as string | null });
  }
  return { schemaVersion: 1, accountId: value.accountId, loginId: value.loginId,
    authenticatedAt: value.authenticatedAt, expiresAt: value.expiresAt, memberships };
}
