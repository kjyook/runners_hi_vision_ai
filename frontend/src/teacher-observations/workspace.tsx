import { useLayoutEffect, useMemo, useRef } from "react";
import type { LoginSessionView } from "@runners-high/contracts";
import { TeacherObservations } from "./TeacherObservations";
import { createTeacherObservationSource } from "./transport";
import { createTeacherIntervalEvidenceSource } from "../interval-evidence-read/transport";
import { legacyPhotoFixture } from "../legacy-photo-fixture";
import type { TeacherObservationEvidencePort } from "./ObservationEvidence";

export function TeacherObservationsWorkspace({ session, evidencePort }: {
  session: LoginSessionView;
  evidencePort?: TeacherObservationEvidencePort;
}) {
  const source = useMemo(() => createTeacherObservationSource(), []);
  const currentCaller = useRef<string | null>(null);
  const memberships = session.memberships.filter(m => m.role === "teacher" || m.role === "facility_admin");
  const generation = JSON.stringify([session.accountId, session.authenticatedAt,
    memberships.map(m => [m.membershipId, m.facilityId, m.role]).sort()]);
  currentCaller.current = memberships.length ? generation : null;
  const evidenceSource = useMemo(() => legacyPhotoFixture ? createTeacherIntervalEvidenceSource({
    currentCaller: () => currentCaller.current,
  }) : undefined, [generation]);
  useLayoutEffect(() => () => evidenceSource?.cancelPending(), [evidenceSource]);
  if (memberships.length === 0) return null;
  const facilities = [...new Map(memberships.map(m =>
    [m.facilityId, { id: m.facilityId, label: m.facilityName }])).values()];
  const date = new Intl.DateTimeFormat("en-CA", {
    timeZone: "Asia/Seoul", year: "numeric", month: "2-digit", day: "2-digit",
  }).format(new Date());
  return <TeacherObservations key={generation} source={source} facilities={facilities} initialServiceDate={date}
    evidencePort={evidencePort ?? evidenceSource} evidenceCallerIdentity={generation} />;
}
