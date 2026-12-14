import { useMemo } from "react";
import type { TeacherIntervalEvidenceRef } from "@runners-high/contracts";
import type { ObservationStudentTarget } from "./transport.ts";
import { SelectedIntervalEvidence } from "../interval-evidence-read/SelectedIntervalEvidence.tsx";
import { bindObservationEvidenceSource } from "./evidence-source.ts";
import type { TeacherObservationEvidencePort } from "./evidence-source.ts";

export type ObservationPhotoRef = TeacherIntervalEvidenceRef;
export type { TeacherObservationEvidencePort } from "./evidence-source.ts";

export function ObservationEvidence({ port, target, directoryVersion, callerIdentity, onForbidden }: {
  port?: TeacherObservationEvidencePort;
  target: ObservationStudentTarget;
  directoryVersion: string;
  callerIdentity: string;
  onForbidden: () => void;
}) {
  const source = useMemo(() => port ? bindObservationEvidenceSource(port, directoryVersion) : null,
    [port, directoryVersion]);
  return <section aria-label="선정 근거 사진"><h4>선정 근거 사진</h4>
    {source ? <SelectedIntervalEvidence source={source} target={target} callerIdentity={callerIdentity} deny={onForbidden} />
      : <p>이 화면에서 열람 가능한 사진이 없습니다. 관찰 통계는 사진 없이 조회됩니다.</p>}
  </section>;
}
