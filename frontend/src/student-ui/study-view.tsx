import type { NavigationResponse, NavStudySessionView, SessionLinkRequest, SessionType, StudyPlanView, SubjectView } from "@runners-high/contracts";
import { useEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import type { AuthController } from "../auth/controller";
import { StudentCaptureWorkspace } from "../capture/workspace";
import type { PhotoRetentionController } from "../capture/retention-controller";
import type { ResumeCaptureAfterRejectedEnd } from "../capture/workspace-controller";
import { endStudySession, type BeforeStudyEnd } from "./study-end";
import { useSearchParams } from "../ui/router";
import { requestKey } from "./api";
import { LiveStatusReporter } from "./live-reporter";
import styles from "./nav.module.css";
import { useStudent } from "./shell";
import { Card, cx, EstimateNote, LoadView, useLoad } from "./ui";
import { formatDuration, formatHm, formatPercent, progressText, STATE_TEXT, UNIT_TEXT } from "./view";

// 학습하기(SPEC-017 디자인, SPEC-018-WI-05): 팀 학습 세션(시작·일시정지·재개·종료)과 팀 촬영 화면을 내 디자인으로 감싼다(Q-07).
// 계획·과목·자습/수업은 세션이 생긴 뒤 연결한다(PUT link). 휴식 = 팀 일시정지. 판독은 1분마다 감독관 최신 상태로 보낸다.

const ISSUE_TEXT: Readonly<Record<string, string>> = {
  forbidden: "이 학생의 학습을 시작할 권한이 없어요.",
  registration_revoked: "이 기기의 등록이 해제됐어요. 학습관에 문의해 주세요.",
  writer_conflict: "다른 탭이나 기기에서 시작한 학습이에요.",
  session_conflict: "현재 학습이 바뀌었어요. 상태를 확인해 주세요.",
  revision_conflict: "다른 요청이 먼저 처리됐어요. 상태를 확인해 주세요.",
  invalid_transition: "지금 상태에서는 할 수 없는 요청이에요.",
};
const manualCaptureRehearsal = import.meta.env.DEV && import.meta.env.VITE_MANUAL_CAPTURE_REHEARSAL === "true";
const ACTION_TEXT = { start: "학습 시작", pause: "휴식하기", resume: "휴식 끝내기", end: "학습 끝내기" } as const;

export function StudyView({ auth, retention }: { auth: AuthController; retention: PhotoRetentionController }) {
  const { api, today, study } = useStudent();
  const ws = useSyncExternalStore(study.subscribe, study.getSnapshot, study.getSnapshot);
  const team = ws.study.snapshot?.session ?? null;
  const teamKey = team ? `${team.sessionId}:${team.state}` : "none";
  const [load, reload] = useLoad(async () => {
    const [current, plans, subjects] = await Promise.all([api.currentSession(), api.plans(today), api.subjects()]);
    return { session: current.session, plans, subjects };
  }, [api, today, teamKey]);
  const [finished, setFinished] = useState<NavStudySessionView | null>(null);
  const [linkError, setLinkError] = useState<string | null>(null);
  const stopCaptureBeforeEnd = useRef<(() => Promise<ResumeCaptureAfterRejectedEnd | null>) | null>(null);
  const pendingLink = useRef<SessionLinkRequest | null>(null);
  const prepareCaptureBeforeStart = useRef<(() => Promise<boolean>) | null>(null);
  const [startNotice, setStartNotice] = useState(false);
  const [fallbackEnding, setFallbackEnding] = useState(false);
  const [captureStartReady, setCaptureStartReady] = useState(false);

  // 시작 전에 고른 계획·유형을 새 팀 세션에 붙인다.
  useEffect(() => {
    const link = pendingLink.current;
    if (!team || team.state === "ended" || !link) return;
    pendingLink.current = null;
    api.linkSession(team.sessionId, link).then(() => { setLinkError(null); reload(); })
      .catch((e: unknown) => setLinkError(e instanceof Error ? e.message : "계획을 연결하지 못했어요."));
  }, [api, team, reload]);

  // 진행 중일 때만 1분 최신 상태를 보낸다. 휴식(일시정지)·종료 중에는 멈춘다.
  const reporter = useMemo(() => new LiveStatusReporter(study), [study]);
  useEffect(() => {
    if (team?.state === "active") reporter.start(); else reporter.stop();
    return () => reporter.stop();
  }, [reporter, team?.sessionId, team?.state]);
  const report = useSyncExternalStore(reporter.subscribe, reporter.getSnapshot, reporter.getSnapshot);

  useEffect(() => {
    if (load.kind !== "error") return;
    const timer = window.setTimeout(reload, 5_000);
    return () => window.clearTimeout(timer);
  }, [load, reload]);

  const beforeEnd: BeforeStudyEnd = () => stopCaptureBeforeEnd.current?.();
  const endWhileDetailsUnavailable = async () => {
    if (!team || fallbackEnding) return;
    setFallbackEnding(true);
    try { await endStudySession(study, team.sessionId, beforeEnd); }
    finally { setFallbackEnding(false); }
  };
  const canStart = (manualCaptureRehearsal || captureStartReady) && ws.study.allowedActions.includes("start");
  const start = async (link: SessionLinkRequest) => {
    setStartNotice(false);
    if (!manualCaptureRehearsal && !await prepareCaptureBeforeStart.current?.()) {
      setStartNotice(true);
      return;
    }
    setFinished(null);
    pendingLink.current = link;
    if (!(await study.command("start"))) pendingLink.current = null;
  };

  return (
    <div className={styles.grid2}>
      <div className={styles.stack}>
        <DeviceStatus />
        {load.kind !== "ready" && team?.state && team.state !== "ended"
          ? <Card title="내 학습">
              <button type="button" className={cx(styles.btn, styles.btnDark)}
                disabled={fallbackEnding || !ws.study.allowedActions.includes("end")}
                onClick={() => void endWhileDetailsUnavailable()}>{ACTION_TEXT.end}</button>
            </Card>
          : load.kind === "error"
            ? <StartForm plans={[]} subjects={[]} canStart={canStart} onStart={start} />
            : <LoadView load={load}>
          {(d) => d.session && d.session.state !== "ended"
            ? <ActiveSession key={d.session.sessionId} session={d.session} plans={d.plans} subjects={d.subjects} onChanged={reload}
                beforeEnd={beforeEnd}
                onFinished={(s) => { setFinished(s); reload(); }} />
            : <>
                <StartForm plans={d.plans} subjects={d.subjects} canStart={canStart} onStart={start} />
                {finished ? <SummaryCard session={finished} /> : <GuideCard />}
              </>}
        </LoadView>}
        {startNotice && <p className={cx(styles.small, styles.muted)} role="status">학습을 시작하려면 이 기기의 저장 폴더가 필요해요.</p>}
        {linkError && <p className={styles.error} role="alert">{linkError}</p>}
      </div>
      <Card title="카메라 측정" extra={<span className={cx(styles.small, styles.muted)}>{reportText(report.phase, report.lastSentAt)}</span>}>
        <EstimateNote>사진은 이 기기에만 저장돼요. 감독관에게는 사진 없이 다섯 관찰 값과 사진 ID만 1분마다 전달돼요.</EstimateNote>
        <div style={{ marginTop: 10 }}>
          <StudentCaptureWorkspace auth={auth} study={study} retention={retention} stopBeforeEnd={stopCaptureBeforeEnd} prepareStudyStart={manualCaptureRehearsal ? undefined : prepareCaptureBeforeStart} onStudyStartReady={setCaptureStartReady}
            onObservation={(envelope, capture) => reporter.observe(envelope, capture)} />
        </div>
      </Card>
    </div>
  );
}

function reportText(phase: string, at: number | null): string {
  if (phase === "idle") return "학습 중에만 보고해요";
  if (at === null) return "첫 판독을 기다리는 중";
  return `감독관 보고 ${new Date(at).toLocaleTimeString("ko-KR", { hour: "2-digit", minute: "2-digit" })}`;
}

/** 팀 학습 세션 기기 연결 상태와 오류(팀 StudentStudyWorkspace 의 상태를 내 디자인으로 표시) */
function DeviceStatus() {
  const { study } = useStudent();
  const ws = useSyncExternalStore(study.subscribe, study.getSnapshot, study.getSnapshot);
  const s = ws.study;
  const connected = ws.phase === "connected" && s.phase === "ready";
  const ending = s.phase === "sending" && s.pendingCommand?.kind === "end";
  const label = ending ? "학습 종료 처리 중"
    : connected ? "학습 기기 연결됨"
    : s.phase === "uncertain" ? "요청 결과 확인 중"
    : ws.phase === "no_membership" ? "학생 학습 권한 없음"
    : "학습 기기 연결 중";
  const issue = ws.issue ?? s.issue;
  return (
    <div className={styles.card} style={{ padding: 14, gap: 8 }}>
      <div className={styles.row} style={{ justifyContent: "space-between" }}>
        <strong className={styles.small} role="status"><span aria-hidden="true" style={{ color: connected ? "#1fa37a" : "#c08a00" }}>●</span> {label}</strong>
        <div className={styles.row}>
          {ws.memberships.length > 1 && (
            <select className={styles.select} value={ws.selectedMembershipId ?? ""} onChange={(e) => study.selectMembership(e.target.value)} aria-label="학습관">
              {ws.memberships.map((m) => <option key={m.membershipId} value={m.membershipId}>{m.facilityName}</option>)}
            </select>
          )}
        </div>
      </div>
      {s.controlledElsewhere && <p className={cx(styles.small, styles.muted)}>다른 탭이나 기기에서 시작한 학습이에요. 그 화면에서 이어 가거나, 여기서 종료한 뒤 새로 시작할 수 있어요.</p>}
      {issue && ["forbidden", "registration_revoked", "writer_conflict", "session_conflict", "revision_conflict", "invalid_transition"].includes(issue)
        && <p className={cx(styles.small, styles.error)} role="alert">{ISSUE_TEXT[issue] ?? "학습관에 문의해 주세요."}</p>}
    </div>
  );
}

function GuideCard() {
  return (
    <Card title="학습 세션 안내">
      <ul className={cx(styles.small, styles.muted)} style={{ margin: 0, paddingLeft: 18, display: "grid", gap: 6 }}>
        <li>학습을 시작하면 공부시간이, 휴식을 빼면 순공시간이 기록돼요.</li>
        <li>학습을 시작하면 AI가 다섯 가지 관찰(자리·휴대폰·고개 숙임·읽기·쓰기·엎드림)로 몰입을 추정해요.</li>
        <li>사진 원본은 이 기기에만 저장되고, 서버에는 사진 ID 와 판독 값만 보내요.</li>
        <li>진도는 원할 때 입력해요. 강제 팝업은 없어요.</li>
      </ul>
    </Card>
  );
}

function PlanPicker({ plans, subjects, value, onChange }: {
  plans: StudyPlanView[]; subjects: SubjectView[]; value: SessionLinkRequest; onChange: (v: SessionLinkRequest) => void;
}) {
  const open = plans.filter((p) => p.status !== "DONE" && p.status !== "SKIPPED");
  return (
    <>
      <label className={styles.field}>학습 계획
        <select className={styles.select} value={value.planId ?? ""} onChange={(e) => onChange({ ...value, planId: e.target.value || null, subjectId: null })}>
          <option value="">계획 없이 공부</option>
          {open.map((p) => <option key={p.planId} value={p.planId}>{p.subjectName ? `${p.subjectName} · ` : ""}{p.title}</option>)}
        </select>
      </label>
      {!value.planId && (
        <label className={styles.field}>과목(선택)
          <select className={styles.select} value={value.subjectId ?? ""} onChange={(e) => onChange({ ...value, subjectId: e.target.value || null })}>
            <option value="">과목 미지정</option>
            {subjects.map((s) => <option key={s.subjectId} value={s.subjectId}>{s.name}</option>)}
          </select>
        </label>
      )}
      <div className={styles.seg} role="group" aria-label="세션 종류">
        {(["SELF_STUDY", "CLASS"] as const satisfies readonly SessionType[]).map((t) => (
          <button key={t} type="button" className={value.sessionType === t ? styles.segActive : undefined} aria-pressed={value.sessionType === t}
            onClick={() => onChange({ ...value, sessionType: t })}>{t === "SELF_STUDY" ? "자습" : "수업"}</button>
        ))}
      </div>
    </>
  );
}

function StartForm({ plans, subjects, canStart, onStart }: {
  plans: StudyPlanView[]; subjects: SubjectView[]; canStart: boolean; onStart: (link: SessionLinkRequest) => Promise<void>;
}) {
  const params = useSearchParams();
  const open = plans.filter((p) => p.status !== "DONE" && p.status !== "SKIPPED");
  const fromUrl = params.get("planId");
  const initial = (fromUrl && open.some((p) => p.planId === fromUrl) ? fromUrl : open[0]?.planId) ?? null;
  const [link, setLink] = useState<SessionLinkRequest>({ planId: initial, subjectId: null, sessionType: "SELF_STUDY" });
  const [busy, setBusy] = useState(false);
  return (
    <Card title="학습 시작">
      <div className={styles.facts}>
        <PlanPicker plans={plans} subjects={subjects} value={link} onChange={setLink} />
        <button type="button" className={cx(styles.btn, styles.btnPrimary)} disabled={busy || !canStart}
          onClick={() => { setBusy(true); void onStart(link).finally(() => setBusy(false)); }}>학습 시작</button>
        {!canStart && <p className={cx(styles.small, styles.muted)}>학습 기기 연결이 확인되면 시작할 수 있어요.</p>}
      </div>
    </Card>
  );
}

function clockOf(sec: number): string {
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = sec % 60;
  return [h, m, s].map((v) => String(v).padStart(2, "0")).join(":");
}

function elapsedNet(s: NavStudySessionView, now: number): number {
  const start = Date.parse(s.startedAt);
  const end = s.endedAt ? Date.parse(s.endedAt) : now;
  let br = 0;
  for (const b of s.breaks) br += Math.max(0, (b.endedAt ? Date.parse(b.endedAt) : now) - Math.max(start, Date.parse(b.startedAt)));
  return Math.max(0, Math.floor((end - start - br) / 1000));
}

function ActiveSession({ session, plans, subjects, onChanged, onFinished, beforeEnd }: {
  session: NavStudySessionView; plans: StudyPlanView[]; subjects: SubjectView[]; onChanged: () => void;
  onFinished: (s: NavStudySessionView) => void; beforeEnd: BeforeStudyEnd;
}) {
  const { api, study } = useStudent();
  const ws = useSyncExternalStore(study.subscribe, study.getSnapshot, study.getSnapshot);
  const allowed = ws.study.allowedActions;
  const [tick, setTick] = useState(() => Date.now());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [editing, setEditing] = useState(false);
  const plan = plans.find((p) => p.planId === session.planId) ?? null;
  const onBreak = session.state === "paused";
  const [nav, reloadNav] = useLoad<NavigationResponse>(() => api.navigation(), [api, session.sessionId, session.state], 60_000);

  useEffect(() => {
    const t = setInterval(() => setTick(Date.now()), 1000);
    return () => clearInterval(t);
  }, []);

  async function act(fn: () => Promise<void>) {
    setBusy(true);
    setError(null);
    try { await fn(); } catch (e) { setError(e instanceof Error ? e.message : "처리하지 못했어요."); } finally { setBusy(false); }
  }
  const command = (kind: "pause" | "resume" | "end") => act(async () => {
    if (kind === "end") {
      const result = await endStudySession(study, session.sessionId, beforeEnd);
      if (result === "ended") { onFinished(await api.session(session.sessionId)); return; }
      setError({
        pending: "학습 종료 결과를 자동으로 확인하고 있어요.",
        restored: "학습 종료가 처리되지 않아 촬영을 다시 시작했어요. 학습 끝내기를 다시 누를 수 있어요.",
        rejected: "학습 종료가 처리되지 않았어요. 학습 끝내기를 다시 눌러 주세요.",
        changed: "현재 학습 상태가 바뀌었어요.",
      }[result]);
      return;
    }
    if (!(await study.command(kind))) { setError("요청을 처리하지 못했어요. 위의 연결 상태를 확인해 주세요."); return; }
    onChanged();
  });
  const suggestion = nav.kind === "ready" ? nav.data.breakRule.suggestion : null;
  const focus = nav.kind === "ready" ? nav.data.currentFocus : null;
  const title = plan ? `${plan.subjectName ? `${plan.subjectName} · ` : ""}${plan.title}` : session.subjectName ?? "자유 학습";

  return (
    <>
      <Card title={title}
        extra={<span className={cx(styles.badge, onBreak ? styles["b-BREAK"] : styles["b-IN_PROGRESS"])}>{onBreak ? "휴식 중" : session.sessionType === "CLASS" ? "수업" : "자습"}</span>}>
        <div className={styles.facts}>
          <div className={styles.timer} aria-live="off">{clockOf(elapsedNet(session, tick))}</div>
          <div className={cx(styles.small, styles.muted)}>{formatHm(session.startedAt)} 시작 · 순공시간(휴식 제외){onBreak && session.openBreak ? ` · ${formatHm(session.openBreak.startedAt)}부터 휴식` : ""}</div>
          <div className={styles.row}>
            {(["pause", "resume", "end"] as const).filter((k) => allowed.includes(k)).map((k) => (
              <button key={k} type="button" disabled={busy}
                className={cx(styles.btn, k === "resume" && styles.btnPrimary, k === "end" && styles.btnDark)}
                onClick={() => void command(k)}>{ACTION_TEXT[k]}</button>
            ))}
            <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => setEditing((v) => !v)}>{editing ? "닫기" : "계획 바꾸기"}</button>
          </div>
          {allowed.length === 0 && ws.study.pendingCommand?.kind !== "end" && <p className={cx(styles.small, styles.muted)}>학습 연결 상태를 자동으로 확인하고 있어요.</p>}
          {error && <p className={styles.error} role="alert">{error}</p>}
          {focus && (
            <p className={cx(styles.small, styles.muted)}>
              최근 {focus.windowMinutes}분 몰입 관찰 비율(AI 추정) {formatPercent(focus.rate)} · 측정 비율 {formatPercent(focus.coverage)}
              {focus.baseRate !== null ? ` · 평소 ${formatPercent(focus.baseRate)}` : ""}
            </p>
          )}
        </div>
      </Card>
      {editing && <LinkEditor session={session} plans={plans} subjects={subjects} onSaved={() => { setEditing(false); onChanged(); }} />}
      {suggestion && !onBreak && (
        <div className={styles.suggest}>
          <strong>잠시 쉬어 갈까요?</strong>
          <span>{suggestion.message}</span>
          <div className={styles.row}>
            <button type="button" className={cx(styles.btn, styles.btnDark)} disabled={busy || !allowed.includes("pause")}
              onClick={() => void act(async () => {
                await api.breakDecision(session.sessionId, suggestion.trigger, "ACCEPTED");
                if (!(await study.command("pause"))) setError("일시정지하지 못했어요. 연결 상태를 확인해 주세요.");
                onChanged();
              })}>휴식하기</button>
            <button type="button" className={styles.btn} disabled={busy}
              onClick={() => void act(async () => { await api.breakDecision(session.sessionId, suggestion.trigger, "SKIPPED"); reloadNav(); })}>계속하기</button>
          </div>
        </div>
      )}
      {plan && <ProgressInput plan={plan} onSaved={onChanged} />}
      <SessionFocus session={session} />
    </>
  );
}

function LinkEditor({ session, plans, subjects, onSaved }: { session: NavStudySessionView; plans: StudyPlanView[]; subjects: SubjectView[]; onSaved: () => void }) {
  const { api } = useStudent();
  const [link, setLink] = useState<SessionLinkRequest>({ planId: session.planId, subjectId: session.planId ? null : session.subjectId, sessionType: session.sessionType });
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  async function save() {
    setBusy(true); setMsg(null);
    try { await api.linkSession(session.sessionId, link); onSaved(); }
    catch (e) { setMsg(e instanceof Error ? e.message : "저장하지 못했어요."); }
    finally { setBusy(false); }
  }
  return (
    <Card title="이 학습의 계획">
      <div className={styles.facts}>
        <PlanPicker plans={plans} subjects={subjects} value={link} onChange={setLink} />
        <button type="button" className={cx(styles.btn, styles.btnPrimary)} disabled={busy} onClick={() => void save()}>저장</button>
        {msg && <p className={styles.error} role="alert">{msg}</p>}
      </div>
    </Card>
  );
}

function SessionFocus({ session }: { session: NavStudySessionView }) {
  const f = session.summary.focus;
  if (!f) return null;
  return (
    <p className={cx(styles.small, styles.muted)}>
      이번 세션 몰입 관찰 비율(AI 추정) {formatPercent(f.rate)} · 측정 비율 {formatPercent(f.coverage)} · 최장 연속 몰입 {formatDuration(f.longestStreakSeconds)}
      {f.rate === null ? " (15분 구간 기록이 쌓이면 보여 드려요)" : ""}
    </p>
  );
}

function ProgressInput({ plan, onSaved }: { plan: StudyPlanView; onSaved: () => void }) {
  const { api } = useStudent();
  const [value, setValue] = useState(String(plan.completedAmount));
  const [key, setKey] = useState(requestKey);
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function save() {
    const n = Number(value);
    if (!Number.isInteger(n) || n < 0) { setMsg("0 이상의 정수를 입력하세요."); return; }
    setBusy(true);
    setMsg(null);
    try {
      const r = await api.progress(plan.planId, n, key);
      setKey(requestKey());
      setMsg(r.plan.status === "DONE" ? "목표를 다 채웠어요!" : `저장했어요. 남은 수량 ${r.remainingAmount ?? "-"}`);
      onSaved();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : "저장하지 못했어요.");
    } finally {
      setBusy(false);
    }
  }

  if (plan.targetAmount === null) {
    return <Card title="진도"><p className={cx(styles.small, styles.muted)}>목표 수량이 없는 계획이에요. 끝나면 계획·루틴 화면에서 완료로 바꿔 주세요.</p></Card>;
  }
  return (
    <Card title="진도 입력" extra={<span className={cx(styles.small, styles.muted)}>{progressText(plan.completedAmount, plan.targetAmount, plan.unit)}</span>}>
      <div className={styles.row}>
        <label className={styles.field} style={{ flex: 1 }}>지금까지 한 양(누적){plan.unit ? ` · ${UNIT_TEXT[plan.unit]}` : ""}
          <input className={styles.input} type="number" min={plan.completedAmount} max={100000} value={value} onChange={(e) => setValue(e.target.value)} />
        </label>
        <button type="button" className={cx(styles.btn, styles.btnPrimary)} style={{ alignSelf: "end" }} disabled={busy} onClick={() => void save()}>저장</button>
      </div>
      {msg && <p className={cx(styles.small, styles.muted)} role="status">{msg}</p>}
    </Card>
  );
}

function SummaryCard({ session }: { session: NavStudySessionView }) {
  const s = session.summary;
  const f = s.focus;
  return (
    <Card title="방금 끝난 학습" extra={<span className={cx(styles.small, styles.muted)}>{formatHm(session.startedAt)}–{formatHm(session.endedAt)}</span>}>
      <div className={styles.kpis} style={{ gridTemplateColumns: "repeat(2, minmax(0, 1fr))" }}>
        <div className={styles.kpi}><h3>공부시간</h3><div className={styles.kpiValue}>{formatDuration(s.studySeconds)}</div></div>
        <div className={cx(styles.kpi, styles.kpiPurple)}><h3>순공시간</h3><div className={styles.kpiValue}>{formatDuration(s.netStudySeconds)}</div><div className={styles.kpiSub}>휴식 {formatDuration(s.breakSeconds)}</div></div>
        <div className={cx(styles.kpi, styles.kpiMint)}><h3>몰입 관찰 비율(AI 추정)</h3><div className={styles.kpiValue}>{f ? formatPercent(f.rate) : "-"}</div><div className={styles.kpiSub}>측정 비율 {f ? formatPercent(f.coverage) : "-"}</div></div>
        <div className={cx(styles.kpi, styles.kpiWhite)}><h3>최장 연속 몰입</h3><div className={styles.kpiValue}>{f ? formatDuration(f.longestStreakSeconds) : "-"}</div><div className={styles.kpiSub}>이석 {f ? `${f.absenceCount}회` : "-"}</div></div>
      </div>
      {f && (
        <p className={cx(styles.small, styles.muted)}>
          {(Object.keys(STATE_TEXT) as (keyof typeof STATE_TEXT)[]).map((k) => `${STATE_TEXT[k]} ${formatDuration(f.stateSeconds[k] ?? 0)}`).join(" · ")}
        </p>
      )}
      <EstimateNote>{f ? "AI 지표는 15분 구간 기록으로 계산해서, 끝난 직후에는 일부가 아직 반영되지 않았을 수 있어요." : "카메라 측정 기록이 없어 AI 지표는 없어요."}</EstimateNote>
    </Card>
  );
}
