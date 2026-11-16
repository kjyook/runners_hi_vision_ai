import { useMemo, useState } from "react";
import type { LoginSessionView } from "@runners-high/contracts";
import { createConfirmationAssignment } from "./confirmation-access";
import { TeacherDailyReport } from "./TeacherDailyReport";
import { createTeacherReportSource } from "./transport";

const seoul = new Intl.DateTimeFormat("en-CA", {
  timeZone: "Asia/Seoul", year: "numeric", month: "2-digit", day: "2-digit",
});

function initialOperatingDay() {
  const now = new Date();
  return seoul.format(now.getTime() - 22 * 60 * 60 * 1000);
}

export function TeacherReportWorkspace({ session }: { session: LoginSessionView }) {
  const source = useMemo(() => createTeacherReportSource(), []);
  const createAssignmentCheck = useMemo(() => (facilityId: string) =>
    createConfirmationAssignment(session, facilityId), [session]);
  const [serviceDate] = useState(initialOperatingDay);
  const memberships = session.memberships.filter(({ role }) => role === "teacher" || role === "facility_admin");
  if (memberships.length === 0) return null;
  const facilities = [...new Map(memberships.map(({ facilityId, facilityName }) =>
    [facilityId, { id: facilityId, label: facilityName }])).values()];
  const generation = JSON.stringify([session.accountId, session.authenticatedAt,
    memberships.map(({ facilityId, membershipId, role }) => JSON.stringify([facilityId, membershipId, role])).sort()]);
  return <TeacherDailyReport key={generation} source={source} facilities={facilities} initialServiceDate={serviceDate}
    access={{ generation, canRead: true }} createAssignmentCheck={createAssignmentCheck} revalidateAccess />;
}
