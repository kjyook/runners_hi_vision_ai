import { useState, useSyncExternalStore } from "react";
import { endStudySession, type BeforeStudyEnd } from "../student-ui/study-end";
import type { StudentStudyState } from "../../lib/study/controller";
import type { StudyWorkspaceController } from "./controller.ts";
import "./study.css";

const messages: Readonly<Record<string, string>> = {
  forbidden: "이 학생의 학습을 시작할 권한이 없습니다.",
  registration_revoked: "기기 등록이 해제되었습니다. 학습관에 문의해 주세요.",
  request_conflict: "이전 연결 요청과 충돌했습니다. 학습관에 문의해 주세요.",
  revision_conflict: "다른 요청이 먼저 처리됐습니다.",
  writer_conflict: "다른 탭이나 기기에서 시작한 학습입니다.",
  session_conflict: "현재 학습 상태가 바뀌었습니다.",
  invalid_transition: "현재 상태에서 할 수 없는 요청입니다.",
};
const actionNames = { start: "학습 시작", pause: "일시정지", resume: "학습 재개", end: "학습 종료" } as const;
export function StudentStudyWorkspace({ controller, canStart, prepareStart, beforeEnd }: {
  controller: StudyWorkspaceController; canStart: boolean;
  prepareStart: () => Promise<boolean> | undefined; beforeEnd: BeforeStudyEnd;
}) {
  const state = useSyncExternalStore(controller.subscribe, controller.getSnapshot, controller.getSnapshot);
  const [busy, setBusy] = useState(false);
  const [startNotice, setStartNotice] = useState(false);
  if (state.phase === "signed_out" || state.phase === "destroyed" || (state.phase === "checking" && !state.memberships.length)) return null;
  const study = state.study;
  const current = study.snapshot?.session;
  const confirmed = state.phase === "connected" && study.phase === "ready";
  const ending = study.phase === "sending" && study.pendingCommand?.kind === "end";
  const label = !current ? "시작 전" : current.state === "active" ? "학습 중" : current.state === "paused" ? "일시정지" : "학습 종료";
  const issue = messages[state.issue ?? study.issue ?? ""];
  const action = async (kind: StudentStudyState["allowedActions"][number]) => {
    setBusy(true);
    setStartNotice(false);
    try {
      if (kind === "start" && !await prepareStart()) { setStartNotice(true); return; }
      if (kind === "end" && current) await endStudySession(controller, current.sessionId, beforeEnd);
      else await controller.command(kind);
    } finally { setBusy(false); }
  };
  return <section className="student-study-workspace" aria-labelledby="student-study-title">
    <div className="student-study-heading"><div><span className="eyebrow">오늘의 학습</span><h2 id="student-study-title">내 학습 시간</h2></div>
      {state.memberships.length > 1 && <label>학습관<select value={state.selectedMembershipId ?? ""} disabled={state.phase === "checking"} onChange={(event) => controller.selectMembership(event.target.value)}>
        {state.memberships.map((m) => <option key={m.membershipId} value={m.membershipId}>{m.facilityName} · {m.studentId}</option>)}
      </select></label>}
    </div>
    {state.phase === "no_membership" ? <p className="student-study-note" role="status">연결된 학생 학습 권한이 없습니다. 학습관에 계정 연결을 문의해 주세요.</p> : <>
      <div className="student-study-status"><span className={confirmed ? "student-study-dot ready" : "student-study-dot"} aria-hidden="true" /><strong aria-live="polite">{confirmed ? label : ending ? "학습 종료 처리 중" : study.phase === "uncertain" ? "요청 결과 확인 중" : "학습 기기 연결 중"}</strong></div>
      {study.snapshot && !confirmed && <p className="student-study-note">마지막으로 확인한 상태: {label}</p>}
      {study.controlledElsewhere && <p className="student-study-note">다른 탭이나 기기에서 시작한 학습입니다. 해당 화면에서 이어가거나, 여기서 종료한 뒤 새로 시작할 수 있습니다.</p>}
      {startNotice && <p className="student-study-note" role="status">학습을 시작하려면 이 기기의 저장 폴더가 필요합니다.</p>}
      {issue && <p className="student-study-alert" role="alert">{issue}</p>}
      <div className="student-study-actions">
        {study.allowedActions.map(kind => <button type="button" className={kind === "start" || kind === "resume" ? "primary-button" : "secondary-button"} key={kind}
          disabled={busy || kind === "start" && !canStart} onClick={() => void action(kind)}>{actionNames[kind]}</button>)}
      </div>
      <p className="student-study-caption">시작·일시정지·재개·종료한 상태를 서버에 기록합니다.</p>
    </>}
  </section>;
}
