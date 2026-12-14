import { useEffect, useLayoutEffect, useMemo, useState } from "react";
import type { LoginSessionView } from "@runners-high/contracts";
import { createConfirmationAssignment } from "./confirmation-access";
import { BoundedDailyReport } from "./BoundedDailyReport";
import { StudentEndReports } from "./StudentEndReports";
import { createBoundedReportSource, createEndReportSource } from "./bounded-transport";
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
  const ended = useMemo(() => createEndReportSource(), []);
  const createAssignmentCheck = useMemo(() => (facilityId: string) =>
    createConfirmationAssignment(session, facilityId), [session]);
  const [serviceDate] = useState(initialOperatingDay);
  const [currentDate] = useState(() => seoul.format(Date.now() - 2 * 60 * 60 * 1000));
  const [mode, setMode] = useState<"checking" | "enabled" | "historical">(legacyPhotoFixture ? "historical" : "checking");
  const [historical, setHistorical] = useState(false);
  const memberships = session.memberships.filter(({ role }) => role === "teacher" || role === "facility_admin");
  const confirmationScope = useMemo(() => (facilityId: string) => session.memberships.some(m =>
    m.facilityId === facilityId && m.role === "facility_admin") ? "facility" as const : "assigned_students" as const, [session]);
  const facilities = [...new Map(memberships.map(({ facilityId, facilityName }) =>
    [facilityId, { id: facilityId, label: facilityName }])).values()];
  const firstFacility = facilities[0]?.id;
  useEffect(() => {
    if (legacyPhotoFixture || !firstFacility) return;
    const request = new AbortController();
    void ended.index({facilityId: firstFacility, serviceDate: currentDate}, null, request.signal).then(result => {
      if (!request.signal.aborted) {
        setMode(result.status === "not_found" && result.reason === "end_report_disabled" ? "historical" : "enabled");
      }
    });
    return () => request.abort();
  }, [currentDate, ended, firstFacility]);
  const generation = JSON.stringify([session.accountId, session.authenticatedAt,
    memberships.map(({ facilityId, membershipId, role }) => JSON.stringify([facilityId, membershipId, role])).sort()]);
  const evidence = useMemo(() => legacyPhotoFixture ? createReportIntervalEvidenceSource({ currentCaller: () => generation }) : undefined, [generation]);
  useLayoutEffect(() => () => evidence?.cancelPending(), [evidence]);
  if (memberships.length === 0) return null;
  if (mode === "checking") return <p role="status">일일 학습 보고를 불러오는 중입니다.</p>;
  return <div className="report-workspace">
    {mode === "enabled" && <nav aria-label="일일 학습 보고 유형" className="teacher-report-actions">
      <button type="button" aria-pressed={!historical} onClick={() => setHistorical(false)}>학생별 종료 보고</button>
      <button type="button" aria-pressed={historical} onClick={() => setHistorical(true)}>기존 학습관 발행본</button>
    </nav>}
    {mode === "historical" || historical ? <BoundedDailyReport key={generation} source={bounded} legacySource={source} facilities={facilities}
    initialServiceDate={serviceDate} generation={generation} accountId={session.accountId}
    renderEvidence={evidence ? (target, document, deny) => document.sourceKind === "interval-v1"
      ? <SelectedIntervalEvidence key={JSON.stringify([generation, target])} source={evidence} target={target} callerIdentity={generation} deny={deny}/>
      : <p>이 보고의 입력 자료에는 구간 선정 사진이 연결되어 있지 않습니다.</p> : undefined}
    createAssignmentCheck={createAssignmentCheck} confirmationScope={confirmationScope} />
      : <StudentEndReports key={generation} source={ended} confirmations={source} facilities={facilities}
          initialDate={currentDate} scope={confirmationScope} assignment={createAssignmentCheck} />}
  </div>;
}
