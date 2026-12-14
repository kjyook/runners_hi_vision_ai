"use client";

import { useEffect, useSyncExternalStore } from "react";
import type { SessionEventKind } from "@runners-high/contracts";
import { StudentStudyController, type StudentStudyIssue } from "../../lib/study/controller";
import styles from "./study.module.css";

const actionLabels: Record<SessionEventKind, string> = {
  start: "학습 시작", pause: "일시정지", resume: "학습 재개", end: "학습 종료",
};
const messages: Record<StudentStudyIssue, string> = {
  revision_conflict: "다른 화면에서 학습 상태가 변경됐습니다. 현재 상태를 확인해 주세요.",
  session_conflict: "학습 기록이 변경됐습니다. 현재 상태를 확인해 주세요.",
  writer_conflict: "다른 화면에서 시작한 학습입니다. 해당 화면에서 이어가거나 학습을 종료해 주세요.",
  invalid_transition: "현재 상태에서는 요청한 동작을 할 수 없습니다.",
  idempotency_conflict: "요청을 확인할 수 없습니다. 상태를 새로 확인한 뒤 다시 시도해 주세요.",
  connection_failed: "서버에 연결하지 못했습니다. 연결이 돌아오면 다시 확인해 주세요.",
  invalid_response: "서버 응답을 확인하지 못했습니다. 다시 확인해 주세요.",
  unauthorized: "로그인을 다시 확인해 주세요.",
  device_denied: "이 기기의 학습 권한을 확인해 주세요.",
  invalid_payload: "요청을 처리하지 못했습니다. 상태를 새로 확인해 주세요.",
  dependency_failure: "일시적으로 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.",
  invalid_command_id: "학습 요청을 준비하지 못했습니다. 상태를 새로 확인해 주세요.",
};

/** Authentication host binds identity and owns controller lifetime. No fixture account is activated here. */
export function StudentStudyPanel({ controller, studentLabel = "학생" }: {
  readonly controller: StudentStudyController;
  readonly studentLabel?: string;
}) {
  const state = useSyncExternalStore(controller.subscribe, controller.getSnapshot, controller.getSnapshot);
  useEffect(() => {
    const syncAvailability = () => {
      const available = document.visibilityState === "visible" && navigator.onLine;
      controller.setAvailable(available);
      if (available) void controller.refresh();
    };
    syncAvailability();
    window.addEventListener("online", syncAvailability);
    window.addEventListener("offline", syncAvailability);
    document.addEventListener("visibilitychange", syncAvailability);
    return () => {
      window.removeEventListener("online", syncAvailability);
      window.removeEventListener("offline", syncAvailability);
      document.removeEventListener("visibilitychange", syncAvailability);
      controller.setAvailable(false);
    };
  }, [controller]);

  const session = state.snapshot?.session;
  const signedOut = state.phase === "signed_out" || state.phase === "unauthorized" || state.phase === "destroyed";
  const title = signedOut ? "로그인이 필요합니다"
    : state.phase === "loading" ? "학습 상태를 확인하고 있습니다"
    : state.phase === "sending" ? "요청을 처리하고 있습니다"
    : state.phase === "uncertain" ? "요청 결과를 확인해 주세요"
    : state.phase === "disconnected" || state.phase === "error" ? "연결을 확인해 주세요"
    : state.controlledElsewhere ? (session?.state === "paused" ? "다른 화면에서 일시정지한 학습입니다" : "다른 화면에서 학습 중입니다")
    : session?.state === "active" ? "학습 중입니다"
    : session?.state === "paused" ? "학습을 잠시 멈췄습니다"
    : session?.state === "ended" ? "학습을 마쳤습니다" : "학습을 시작해 보세요";
  const lastState = session?.state === "active" ? "학습 중" : session?.state === "paused" ? "일시정지"
    : session?.state === "ended" ? "학습 종료" : "시작 전";

  return (
    <section className={styles.panel} aria-labelledby="study-status-title" aria-busy={state.phase === "loading" || state.phase === "sending"}>
      <p className={styles.eyebrow}>{signedOut ? "나의 학습" : `${studentLabel}의 학습`}</p>
      <div role="status" aria-live="polite" aria-atomic="true">
        <h2 id="study-status-title">{title}</h2>
        {signedOut ? <p>로그인과 기기 권한을 확인한 뒤 학습을 시작할 수 있습니다.</p>
          : state.pendingCommand ? <p>처리 결과가 확인될 때까지 새 학습 요청을 기다립니다. 다시 시도해도 같은 요청을 확인합니다.</p>
          : state.controlledElsewhere ? <p>처음 시작한 화면에서 이어가세요. 해당 화면을 사용할 수 없으면 학습을 종료한 뒤 이 화면에서 다시 시작할 수 있습니다.</p>
          : <p>일시정지하거나 종료하면 새로운 학습용 촬영과 분석을 멈춥니다.</p>}
      </div>
      {state.snapshot && state.phase !== "ready" && <p className={styles.lastConfirmed}>마지막으로 확인한 상태: {lastState}</p>}
      {state.issue && <p className={styles.issue} role="alert">{messages[state.issue]}</p>}
      <div className={styles.actions} aria-label="학습 제어">
        {state.allowedActions.map((kind) => <button key={kind} type="button"
          className={kind === "end" ? styles.secondary : styles.primary}
          onClick={() => { void controller.command(kind); }}>{actionLabels[kind]}</button>)}
        {state.pendingCommand && <button type="button" className={styles.primary}
          disabled={!state.available || state.phase === "sending"}
          onClick={() => { void controller.retryPending(); }}>요청 결과 다시 확인</button>}
        {!signedOut && <button type="button" className={styles.secondary}
          disabled={!state.available || state.phase === "sending" || state.phase === "loading"}
          onClick={() => { void controller.refresh(); }}>상태 새로 확인</button>}
      </div>
    </section>
  );
}
