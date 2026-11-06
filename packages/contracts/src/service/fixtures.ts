import type { IdentityDirectory, ServiceAuthSession } from "./identity.js";
import type { ReadyRosterPage, UnavailableRoster } from "./roster.js";

/** Entirely fictional contract fixtures; no provider authentication or operational policy implied. */
export const serviceFixtureNow = "2026-11-03T03:00:00.000Z";
const validFrom = "2026-11-01T00:00:00.000Z";
export function createIdentityFixture(): IdentityDirectory {
  return {
    schemaVersion: 1, directoryVersion: "directory-v1",
    accounts: ["student-account-a", "student-account-b", "student-account-c", "teacher-account-a", "teacher-account-b", "admin-account-a"].map((accountId) => ({ accountId, status: "active" })),
    facilities: [{ facilityId: "facility-a", status: "active" }, { facilityId: "facility-b", status: "active" }],
    students: [
      { studentId: "student-a", facilityId: "facility-a", displayName: "가상 학생 A", status: "active" },
      { studentId: "student-b", facilityId: "facility-a", displayName: "가상 학생 B", status: "active" },
      { studentId: "student-c", facilityId: "facility-b", displayName: "가상 학생 C", status: "active" },
    ],
    memberships: [
      { membershipId: "member-student-a", accountId: "student-account-a", facilityId: "facility-a", role: "student", studentId: "student-a", validFrom, validUntil: null },
      { membershipId: "member-student-b", accountId: "student-account-b", facilityId: "facility-a", role: "student", studentId: "student-b", validFrom, validUntil: null },
      { membershipId: "member-student-c", accountId: "student-account-c", facilityId: "facility-b", role: "student", studentId: "student-c", validFrom, validUntil: null },
      { membershipId: "member-teacher-a", accountId: "teacher-account-a", facilityId: "facility-a", role: "teacher", studentId: null, validFrom, validUntil: null },
      { membershipId: "member-teacher-b", accountId: "teacher-account-b", facilityId: "facility-b", role: "teacher", studentId: null, validFrom, validUntil: null },
      { membershipId: "member-admin-a", accountId: "admin-account-a", facilityId: "facility-a", role: "facility_admin", studentId: null, validFrom, validUntil: null },
    ],
    teacherAssignments: [
      { assignmentId: "assignment-a", teacherAccountId: "teacher-account-a", facilityId: "facility-a", studentId: "student-a", validFrom, validUntil: null },
      { assignmentId: "assignment-c", teacherAccountId: "teacher-account-b", facilityId: "facility-b", studentId: "student-c", validFrom, validUntil: null },
    ],
  };
}
export function createSessionFixture(accountId = "student-account-a"): ServiceAuthSession {
  return { sessionId: `session-${accountId}`, accountId, issuedAt: "2026-11-03T00:00:00.000Z",
    expiresAt: "2026-11-04T00:00:00.000Z", revokedAt: null };
}
export function createRosterFixturePages(): readonly ReadyRosterPage[] {
  const directory = createIdentityFixture();
  const common = { status: "ready" as const, facilityId: "facility-a", snapshotId: "snapshot-a", rosterVersion: "roster-v1",
    scopeKey: "admin-a-v1", effectiveAt: serviceFixtureNow, generatedAt: serviceFixtureNow, totalCount: 2, limit: 1 };
  return [
    { ...common, offset: 0, nextOffset: 1, items: [{ ...directory.students[0]!, teacherAccountIds: ["teacher-account-a"] }] },
    { ...common, offset: 1, nextOffset: null, items: [{ ...directory.students[1]!, teacherAccountIds: [] }] },
  ];
}
export function createEmptyRosterFixture(): ReadyRosterPage {
  return { ...createRosterFixturePages()[0]!, totalCount: 0, offset: 0, nextOffset: null, items: [] };
}
export function createUnavailableRosterFixture(reason: UnavailableRoster["reason"] = "provider_error"): UnavailableRoster {
  return { status: "unavailable", facilityId: "facility-a", reason };
}
/** Malformed cases are intentionally unknown, and must not be treated as valid service records. */
export function createInvalidIdentityFixtures(): Readonly<Record<string, unknown>> {
  const duplicate = createIdentityFixture();
  return {
    unsupportedVersion: { ...createIdentityFixture(), schemaVersion: 2 },
    missingStudents: { ...createIdentityFixture(), students: undefined },
    duplicateAccount: { ...duplicate, accounts: [...duplicate.accounts, duplicate.accounts[0]] },
    invalidPeriod: { ...createIdentityFixture(), memberships: [{ ...createIdentityFixture().memberships[0], validUntil: validFrom }] },
    forgedClientRole: { accountId: "student-account-a", role: "facility_admin", facilityId: "facility-a" },
  };
}
