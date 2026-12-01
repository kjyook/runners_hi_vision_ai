import { useSyncExternalStore } from "react";
import type { StudyWorkspaceController } from "./controller.ts";
import "./study.css";

const messages: Readonly<Record<string, string>> = {
  unauthenticated: "로그인 시간이 지났습니다. 로그인 상태를 다시 확인해 주세요.",
  unauthorized: "현재 학생의 학습 권한을 확인할 수 없습니다. 로그인 상태를 다시 확인해 주세요.",
  forbidden: "이 학생의 학습을 시작할 권한이 없습니다.",
  device_denied: "이 기기의 연결 권한을 확인할 수 없습니다. 다시 연결해 주세요.",
  proof_required: "이 브라우저의 등록 정보를 확인할 수 없습니다. 학습관에 문의해 주세요.",
  connection_expired: "기기 연결 시간이 지났습니다. 다시 연결해 주세요.",
  connection_disconnected: "기기 연결이 해제되었습니다. 다시 연결해 주세요.",
  registration_expired: "기기 등록 기간이 지났습니다. 다시 연결해 주세요.",
  registration_revoked: "기기 등록이 해제되었습니다. 다시 연결해 주세요.",
  temporarily_unavailable: "서버에 잠시 연결할 수 없습니다.", dependency_failure: "학습 결과를 확인하지 못했습니다. 잠시 후 다시 확인해 주세요.",
  csrf_rejected: "요청을 확인하지 못했습니다. 다시 시도해 주세요.",
  network_error: "인터넷 연결을 확인해 주세요.", connection_failed: "연결을 확인하지 못했습니다.",
  timeout: "응답이 늦어지고 있습니다. 결과를 확인한 뒤 다시 시도해 주세요.",
  invalid_response: "서버 응답을 확인하지 못했습니다. 상태를 다시 확인해 주세요.",
  invalid_payload: "요청을 확인하지 못했습니다.", invalid_input: "연결 정보를 확인하지 못했습니다.",
  capacity_exceeded: "지금은 새 기기를 연결할 수 없습니다. 학습관에 문의해 주세요.",
  request_conflict: "이전 연결 요청과 충돌했습니다. 학습관에 문의해 주세요.", version_conflict: "기기 연결 정보가 바뀌었습니다. 다시 연결해 주세요.",
  revision_conflict: "다른 요청이 먼저 처리됐습니다. 현재 상태를 확인해 주세요.",
  writer_conflict: "다른 탭이나 기기에서 시작한 학습입니다.", session_conflict: "현재 학습이 바뀌었습니다. 상태를 확인해 주세요.",
  invalid_transition: "현재 상태에서 할 수 없는 요청입니다.", idempotency_conflict: "이전 요청과 충돌했습니다. 상태를 다시 확인해 주세요.",
};
const actionNames = { start: "학습 시작", pause: "일시정지", resume: "학습 재개", end: "학습 종료" } as const;
export function StudentStudyWorkspace({ controller }: { controller: StudyWorkspaceController }) {
  const state = useSyncExternalStore(controller.subscribe, controller.getSnapshot, controller.getSnapshot);
  if (state.phase === "signed_out" || state.phase === "destroyed" || (state.phase === "checking" && !state.memberships.length)) return null;
  const study = state.study;
  const current = study.snapshot?.session;
  const confirmed = state.phase === "connected" && study.phase === "ready";
  const ending = study.phase === "sending" && study.pendingCommand?.kind === "end";
  const label = !current ? "시작 전" : current.state === "active" ? "학습 중" : current.state === "paused" ? "일시정지" : "학습 종료";
  const issue = state.issue ?? study.issue;
  return <section className="student-study-workspace" aria-labelledby="student-study-title">
    <div className="student-study-heading"><div><span className="eyebrow">오늘의 학습</span><h2 id="student-study-title">내 학습 시간</h2></div>
      {state.memberships.length > 1 && <label>학습관<select value={state.selectedMembershipId ?? ""} disabled={state.phase === "checking"} onChange={(event) => controller.selectMembership(event.target.value)}>
        {state.memberships.map((m) => <option key={m.membershipId} value={m.membershipId}>{m.facilityName} · {m.studentId}</option>)}
      </select></label>}
    </div>
    {state.phase === "no_membership" ? <p className="student-study-note" role="status">연결된 학생 학습 권한이 없습니다. 학습관에 계정 연결을 문의해 주세요.</p> : <>
      <div className="student-study-status"><span className={confirmed ? "student-study-dot ready" : "student-study-dot"} aria-hidden="true" /><strong aria-live="polite">{confirmed ? label : ending ? "학습 종료 처리 중" : study.phase === "uncertain" ? "요청 결과 확인 필요" : state.phase === "connecting" ? "기기 연결 확인 중" : state.phase === "checking" ? "로그인 권한 확인 중" : state.phase === "disconnected" ? "학습 연결 중단" : study.phase === "loading" ? "학습 상태 확인 중" : "학습 연결 확인 필요"}</strong></div>
      {study.snapshot && !confirmed && <p className="student-study-note">마지막으로 확인한 상태: {label}</p>}
      {study.controlledElsewhere && <p className="student-study-note">다른 탭이나 기기에서 시작한 학습입니다. 해당 화면에서 이어가거나, 여기서 종료한 뒤 새로 시작할 수 있습니다.</p>}
      {study.phase === "uncertain" && <p className="student-study-note" role="status">요청이 저장됐을 수 있습니다. 같은 요청을 다시 확인하면 중복 학습을 만들지 않습니다.</p>}
      {issue && <p className="student-study-alert" role="alert">{messages[issue] ?? "처리 결과를 확인하지 못했습니다. 상태를 다시 확인해 주세요."}</p>}
      <div className="student-study-actions">
        {study.allowedActions.map((kind) => <button type="button" className={kind === "start" || kind === "resume" ? "primary-button" : "secondary-button"} key={kind} onClick={() => void controller.command(kind)}>{actionNames[kind]}</button>)}
        {study.pendingCommand && <button type="button" className="secondary-button" disabled={state.phase !== "connected" || study.phase === "sending"} onClick={() => void controller.retryPending()}>같은 요청 다시 확인</button>}
        <button type="button" className="text-button" disabled={state.phase === "connecting" || state.phase === "checking" || study.phase === "sending"} onClick={() => void controller.refresh()}>{state.phase === "connected" ? "상태 다시 확인" : "다시 연결"}</button>
      </div>
      <p className="student-study-caption">시작·일시정지·재개·종료한 상태를 서버에 기록합니다.</p>
    </>}
  </section>;
}
