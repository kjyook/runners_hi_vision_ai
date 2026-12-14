import { hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord, isStudentProfile, type StudentProfile } from './identity.js';
import { loginIdPattern } from './auth-session.js';

export const rosterManagementLimits = Object.freeze({ pageSize: 100, teacherIds: 100, managedAccounts: 1000, jsonBytes: 16384 });
export const isDirectoryVersion = (value: unknown): value is string => typeof value === 'string' && /^directory-v[1-9][0-9]{0,18}$/.test(value) && BigInt(value.slice(11)) <= 9223372036854775807n;
export function isIssuedPassword(value: unknown): value is string {
  if (typeof value !== 'string' || value.length < 12) return false;
  let bytes = 0;
  for (const char of value) {
    const point = char.codePointAt(0)!;
    if (point >= 0xd800 && point <= 0xdfff) return false;
    bytes += point <= 0x7f ? 1 : point <= 0x7ff ? 2 : point <= 0xffff ? 3 : 4;
    if (bytes > 72) return false;
  }
  return true;
}
const validName = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0 && value.length <= 200 && !Array.from(value).some(c => c.charCodeAt(0) < 32 || c.charCodeAt(0) === 127);
const shape = (value: unknown, keys: readonly string[]): value is Record<string, unknown> => isServiceRecord(value) && hasServiceKeys(value, keys);
const ids = (value: unknown): value is string[] => Array.isArray(value) && value.length <= rosterManagementLimits.teacherIds && Array.from(value).every(isServiceId) && new Set(value).size === value.length;
export interface DirectoryMutation { readonly expectedDirectoryVersion: string }
export interface CreateTeacherRequest extends DirectoryMutation { readonly loginId: string; readonly initialPassword: string }
export interface CreateStudentRequest extends CreateTeacherRequest { readonly displayName: string }
export interface UpdateStudentRequest extends DirectoryMutation { readonly displayName: string; readonly status: 'active' | 'inactive' }
export interface SetStudentTeachersRequest extends DirectoryMutation { readonly teacherAccountIds: readonly string[] }
export interface ResetManagedPasswordRequest extends DirectoryMutation { readonly newPassword: string }
export interface ChangeOwnPasswordRequest { readonly currentPassword: string; readonly newPassword: string }
export interface CreateRosterSnapshotRequest { readonly limit: number }
export function parseDirectoryMutation(v: unknown): DirectoryMutation | null { return shape(v, ['expectedDirectoryVersion']) && isDirectoryVersion(v.expectedDirectoryVersion) ? { expectedDirectoryVersion: v.expectedDirectoryVersion } : null; }
export function parseCreateTeacherRequest(v: unknown): CreateTeacherRequest | null {
  return shape(v, ['expectedDirectoryVersion','loginId','initialPassword']) && isDirectoryVersion(v.expectedDirectoryVersion) && typeof v.loginId === 'string' && loginIdPattern.test(v.loginId) && isIssuedPassword(v.initialPassword) ? { expectedDirectoryVersion: v.expectedDirectoryVersion, loginId: v.loginId, initialPassword: v.initialPassword } : null;
}
export function parseCreateStudentRequest(v: unknown): CreateStudentRequest | null {
  if (!shape(v, ['expectedDirectoryVersion','loginId','initialPassword','displayName']) || !validName(v.displayName)) return null;
  const teacher = parseCreateTeacherRequest({ expectedDirectoryVersion: v.expectedDirectoryVersion, loginId: v.loginId, initialPassword: v.initialPassword });
  return teacher ? { ...teacher, displayName: v.displayName } : null;
}
export function parseUpdateStudentRequest(v: unknown): UpdateStudentRequest | null { return shape(v, ['expectedDirectoryVersion','displayName','status']) && isDirectoryVersion(v.expectedDirectoryVersion) && validName(v.displayName) && (v.status === 'active' || v.status === 'inactive') ? { expectedDirectoryVersion: v.expectedDirectoryVersion, displayName: v.displayName, status: v.status } : null; }
export function parseSetStudentTeachersRequest(v: unknown): SetStudentTeachersRequest | null { return shape(v, ['expectedDirectoryVersion','teacherAccountIds']) && isDirectoryVersion(v.expectedDirectoryVersion) && ids(v.teacherAccountIds) ? { expectedDirectoryVersion: v.expectedDirectoryVersion, teacherAccountIds: [...v.teacherAccountIds] } : null; }
export function parseResetManagedPasswordRequest(v: unknown): ResetManagedPasswordRequest | null { return shape(v, ['expectedDirectoryVersion','newPassword']) && isDirectoryVersion(v.expectedDirectoryVersion) && isIssuedPassword(v.newPassword) ? { expectedDirectoryVersion: v.expectedDirectoryVersion, newPassword: v.newPassword } : null; }
export function parseChangeOwnPasswordRequest(v: unknown): ChangeOwnPasswordRequest | null { return shape(v, ['currentPassword','newPassword']) && typeof v.currentPassword === 'string' && v.currentPassword.length > 0 && v.currentPassword.length <= 1024 && isIssuedPassword(v.newPassword) ? { currentPassword: v.currentPassword, newPassword: v.newPassword } : null; }
export function parseCreateRosterSnapshotRequest(v: unknown): CreateRosterSnapshotRequest | null { return shape(v, ['limit']) && Number.isInteger(v.limit) && Number(v.limit) >= 1 && Number(v.limit) <= 100 ? { limit: Number(v.limit) } : null; }
export function parseRosterOffset(value: unknown): number | null { return typeof value === 'string' && /^(0|[1-9][0-9]*)$/.test(value) && Number.isSafeInteger(Number(value)) && Number(value) <= 1000 ? Number(value) : null; }

export interface DirectoryVersionResult { readonly directoryVersion: string }
export interface CreatedTeacherResult extends DirectoryVersionResult { readonly accountId: string; readonly loginId: string; readonly membershipId: string }
export interface CreatedStudentResult extends CreatedTeacherResult { readonly student: StudentProfile }
export interface UpdatedStudentResult extends DirectoryVersionResult { readonly student: StudentProfile }
export interface StudentTeachersResult extends DirectoryVersionResult { readonly studentId: string; readonly teacherAccountIds: readonly string[] }
export interface ManagedAccount {
  readonly accountId: string; readonly loginId: string; readonly role: 'student' | 'teacher'; readonly studentId: string | null;
  readonly membershipId: string; readonly membershipActive: boolean; readonly accountStatus: 'active' | 'disabled';
  /** Server decision for the current actor, never computed from client membership claims. */
  readonly passwordResetAllowed: boolean;
}
export interface ManagedAccountsResult extends DirectoryVersionResult { readonly facilityId: string; readonly effectiveAt: string; readonly accounts: readonly ManagedAccount[] }
export function parseDirectoryVersionResult(v: unknown): DirectoryVersionResult | null { return shape(v, ['directoryVersion']) && isDirectoryVersion(v.directoryVersion) ? { directoryVersion: v.directoryVersion } : null; }
export function parseCreatedTeacherResult(v: unknown): CreatedTeacherResult | null { return shape(v, ['directoryVersion','accountId','loginId','membershipId']) && isDirectoryVersion(v.directoryVersion) && isServiceId(v.accountId) && isServiceId(v.membershipId) && typeof v.loginId === 'string' && loginIdPattern.test(v.loginId) ? { directoryVersion: v.directoryVersion, accountId: v.accountId, loginId: v.loginId, membershipId: v.membershipId } : null; }
export function parseCreatedStudentResult(v: unknown): CreatedStudentResult | null {
  if (!shape(v, ['directoryVersion','accountId','loginId','membershipId','student']) || !isStudentProfile(v.student)) return null;
  const teacher = parseCreatedTeacherResult({ directoryVersion: v.directoryVersion, accountId: v.accountId, loginId: v.loginId, membershipId: v.membershipId });
  return teacher ? { ...teacher, student: { ...v.student } } : null;
}
export function parseUpdatedStudentResult(v: unknown): UpdatedStudentResult | null { return shape(v, ['directoryVersion','student']) && isDirectoryVersion(v.directoryVersion) && isStudentProfile(v.student) ? { directoryVersion: v.directoryVersion, student: { ...v.student } } : null; }
export function parseStudentTeachersResult(v: unknown): StudentTeachersResult | null { return shape(v, ['directoryVersion','studentId','teacherAccountIds']) && isDirectoryVersion(v.directoryVersion) && isServiceId(v.studentId) && ids(v.teacherAccountIds) ? { directoryVersion: v.directoryVersion, studentId: v.studentId, teacherAccountIds: [...v.teacherAccountIds] } : null; }
export function parseManagedAccountsResult(v: unknown): ManagedAccountsResult | null {
  if (!shape(v, ['directoryVersion','facilityId','effectiveAt','accounts']) || !isDirectoryVersion(v.directoryVersion) || !isServiceId(v.facilityId) || !isServiceInstant(v.effectiveAt) || !Array.isArray(v.accounts) || v.accounts.length > 1000) return null;
  const accounts: ManagedAccount[] = []; const seen = new Set<string>();
  for (const a of v.accounts) {
    if (!shape(a, ['accountId','loginId','role','studentId','membershipId','membershipActive','accountStatus','passwordResetAllowed']) || !isServiceId(a.accountId) || !isServiceId(a.membershipId) || seen.has(a.membershipId) || typeof a.loginId !== 'string' || !loginIdPattern.test(a.loginId) || typeof a.role !== 'string' || !['student','teacher'].includes(a.role) || (a.role === 'student' ? !isServiceId(a.studentId) : a.studentId !== null) || typeof a.membershipActive !== 'boolean' || typeof a.passwordResetAllowed !== 'boolean' || typeof a.accountStatus !== 'string' || !['active','disabled'].includes(a.accountStatus)) return null;
    seen.add(a.membershipId); accounts.push({ ...a } as unknown as ManagedAccount);
  }
  return { directoryVersion: v.directoryVersion, facilityId: v.facilityId, effectiveAt: v.effectiveAt, accounts };
}
export const rosterManagementErrorStatuses = Object.freeze({ invalid_input: 400, unauthenticated: 401, csrf_rejected: 403, forbidden: 403, duplicate_login_id: 409, version_conflict: 409, snapshot_expired: 409, invalid_assignment: 409, period_conflict: 409, reset_not_allowed: 403, invalid_credentials: 401, capacity_exceeded: 409, temporarily_unavailable: 503 });
export type RosterManagementErrorCode = keyof typeof rosterManagementErrorStatuses;
export function parseRosterManagementError(v: unknown): { readonly code: RosterManagementErrorCode } | null { return shape(v, ['code']) && typeof v.code === 'string' && Object.hasOwn(rosterManagementErrorStatuses, v.code) ? { code: v.code as RosterManagementErrorCode } : null; }
export function createRosterManagementFixture(): ManagedAccountsResult { return { directoryVersion: 'directory-v1', facilityId: 'facility-a', effectiveAt: '2026-11-03T00:00:00.000Z', accounts: [{ accountId: 'teacher-account-a', loginId: 'teacher.a', role: 'teacher', studentId: null, membershipId: 'teacher-membership-a', membershipActive: true, accountStatus: 'active', passwordResetAllowed: true }] }; }
