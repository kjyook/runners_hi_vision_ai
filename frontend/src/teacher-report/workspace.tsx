import { useLayoutEffect, useMemo, useState } from "react";
import type { LoginSessionView } from "@runners-high/contracts";
import { createConfirmationAssignment } from "./confirmation-access";
import { BoundedDailyReport } from "./BoundedDailyReport";
import { createBoundedReportSource } from "./bounded-transport";
import { createTeacherReportSource } from "./transport";
import { createReportIntervalEvidenceSource } from "../interval-evidence-read/transport";
import { SelectedIntervalEvidence } from "../interval-evidence-read/SelectedIntervalEvidence";
import { legacyPhotoFixture } from "../legacy-photo-fixture";

const seoul = new Intl.DateTimeFormat("en-CA", {
  timeZone: "Asia/Seoul", year: "numeric", month: "2-digit", day: "2-digit",
});

function initialOperatingDay() {
  const now = new Date();
  return seoul.format(now.getTime() - 22 * 60 * 60 * 1000);
}

export function TeacherReportWorkspace({ session }: { session: LoginSessionView }) {
  const source = useMemo(() => {
    const legacy = createTeacherReportSource();
    if (legacyPhotoFixture) return legacy;
    return { ...legacy, readEvidence: undefined };
  }, []);
  const bounded = useMemo(() => createBoundedReportSource(), []);
  const createAssignmentCheck = useMemo(() => (facilityId: string) =>
    createConfirmationAssignment(session, facilityId), [session]);
  const [serviceDate] = useState(initialOperatingDay);
  const memberships = session.memberships.filter(({ role }) => role === "teacher" || role === "facility_admin");
  const facilities = [...new Map(memberships.map(({ facilityId, facilityName }) =>
    [facilityId, { id: facilityId, label: facilityName }])).values()];
  const generation = JSON.stringify([session.accountId, session.authenticatedAt,
    memberships.map(({ facilityId, membershipId, role }) => JSON.stringify([facilityId, membershipId, role])).sort()]);
  const evidence = useMemo(() => legacyPhotoFixture ? createReportIntervalEvidenceSource({ currentCaller: () => generation }) : undefined, [generation]);
  useLayoutEffect(() => () => evidence?.cancelPending(), [evidence]);
  if (memberships.length === 0) return null;
  return <BoundedDailyReport key={generation} source={bounded} legacySource={source} facilities={facilities}
    initialServiceDate={serviceDate} generation={generation} accountId={session.accountId}
    renderEvidence={evidence ? (target, document, deny) => document.sourceKind === "interval-v1"
      ? <SelectedIntervalEvidence key={JSON.stringify([generation, target])} source={evidence} target={target} callerIdentity={generation} deny={deny}/>
      : <p>이 보고의 입력 자료에는 구간 선정 사진이 연결되어 있지 않습니다.</p> : undefined}
    createAssignmentCheck={createAssignmentCheck} confirmationScope={facilityId => memberships.some(m =>
      m.facilityId === facilityId && m.role === "facility_admin") ? "facility" : "assigned_students"} />;
}
