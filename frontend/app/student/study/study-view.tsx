"use client";

import type { NavigationResponse, SessionType, StudyPlanView, NavStudySessionView, SubjectView, VisionCategories } from "@runners-high/contracts";
import { useSearchParams } from "next/navigation";
import { useEffect, useState } from "react";
import { newSessionId } from "../../../lib/student/capture";
import { requestKey } from "../../../lib/student-nav/api";
import { formatDuration, formatHm, formatPercent, progressText, STATE_TEXT, UNIT_TEXT } from "../../../lib/student-nav/view";
import styles from "../nav.module.css";
import { useStudent } from "../student-shell";
import { Card, cx, EstimateNote, LoadView, Placeholder, useLoad } from "../ui";
import { useCamera } from "./use-camera";

const CHECKS: { key: keyof VisionCategories; label: string }[] = [
  { key: "presence", label: "자리에 있음" },
  { key: "lyingDown", label: "엎드림" },
  { key: "phoneUsage", label: "휴대폰 사용" },
  { key: "headDown", label: "고개 숙임" },
  { key: "handVisible", label: "손 보임" },
];

/** 학습하기(SPEC-016 WI-05): 세션 시작·휴식·종료, 진도 입력, 카메라 측정(기존 수신 API), 세션 요약 */
export function StudyView() {
  const { api, today } = useStudent();
  const [load, reload] = useLoad(async () => {
    const [current, plans, subjects] = await Promise.all([api.currentSession(), api.plans(today), api.subjects()]);
    return { session: current.session, plans, subjects };
  }, [api, today]);
  const [finished, setFinished] = useState<NavStudySessionView | null>(null);
  return (
    <LoadView load={load} onRetry={reload}>
      {(d) => d.session
        ? <ActiveSession key={d.session.sessionId} session={d.session} plans={d.plans} onChanged={reload} onFinished={(s) => { setFinished(s); reload(); }} />
        : (
          <div className={styles.grid2}>
            <StartForm plans={d.plans} subjects={d.subjects} onStarted={() => { setFinished(null); reload(); }} />
            {finished ? <SummaryCard session={finished} /> : (
              <Card title="학습 세션 안내">
                <ul className={cx(styles.small, styles.muted)} style={{ margin: 0, paddingLeft: 18, display: "grid", gap: 6 }}>
                  <li>학습을 시작하면 공부시간이, 휴식을 빼면 순공시간이 기록돼요.</li>
                  <li>카메라를 켜면 AI 가 자세로 몰입을 추정해요(이미지는 행동이 감지된 순간에만 감독관 확인용으로 저장).</li>
                  <li>진도는 원할 때 입력해요. 강제 팝업은 없어요.</li>
                  <li>이 화면을 떠나면 카메라 측정이 멈춰요. 학습 세션은 계속 이어져요.</li>
                </ul>
              </Card>
            )}
          </div>
        )}
    </LoadView>
  );
}

function StartForm({ plans, subjects, onStarted }: { plans: StudyPlanView[]; subjects: SubjectView[]; onStarted: () => void }) {
  const { api, me } = useStudent();
  const params = useSearchParams();
  const open = plans.filter((p) => p.status !== "DONE" && p.status !== "SKIPPED");
  const initialPlan = Number(params.get("planId")) || open[0]?.planId || "";
  const [planId, setPlanId] = useState<number | "">(initialPlan);
  const [subjectId, setSubjectId] = useState<number | "">("");
  const [type, setType] = useState<SessionType>("SELF_STUDY");
  const [useCam, setUseCam] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function start() {
    setBusy(true);
    setError(null);
    try {
      await api.startSession({
        planId: planId === "" ? null : planId,
        subjectId: planId === "" && subjectId !== "" ? subjectId : null,
        sessionType: type,
        monitoringSessionId: useCam ? newSessionId(me.studentId, Date.now()) : null,
      }, requestKey());
      onStarted();
    } catch (e) {
      setError(e instanceof Error ? e.message : "시작하지 못했습니다.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card title="학습 시작">
      <div className={styles.facts}>
        <label className={styles.field}>학습 계획
          <select className={styles.select} value={planId} onChange={(e) => setPlanId(e.target.value ? Number(e.target.value) : "")}>
            <option value="">계획 없이 공부</option>
            {open.map((p) => <option key={p.planId} value={p.planId}>{p.subjectName ? `${p.subjectName} · ` : ""}{p.title}</option>)}
          </select>
        </label>
        {planId === "" && (
          <label className={styles.field}>과목(선택)
            <select className={styles.select} value={subjectId} onChange={(e) => setSubjectId(e.target.value ? Number(e.target.value) : "")}>
              <option value="">과목 미지정</option>
              {subjects.map((s) => <option key={s.subjectId} value={s.subjectId}>{s.name}</option>)}
            </select>
          </label>
        )}
        <div className={styles.seg} role="group" aria-label="세션 종류">
          {(["SELF_STUDY", "CLASS"] as const).map((t) => (
            <button key={t} type="button" className={type === t ? styles.segActive : undefined} aria-pressed={type === t} onClick={() => setType(t)}>
              {t === "SELF_STUDY" ? "자습" : "수업"}
            </button>
          ))}
        </div>
        <label className={styles.row}><input type="checkbox" checked={useCam} onChange={(e) => setUseCam(e.target.checked)} /> 카메라로 몰입 측정하기</label>
        {error && <p className={styles.error} role="alert">{error}</p>}
        <button type="button" className={cx(styles.btn, styles.btnPrimary)} disabled={busy} onClick={() => void start()}>학습 시작</button>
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

function ActiveSession({ session, plans, onChanged, onFinished }: {
  session: NavStudySessionView; plans: StudyPlanView[]; onChanged: () => void; onFinished: (s: NavStudySessionView) => void;
}) {
  const { api, me, token } = useStudent();
  const cam = useCamera(token, me.studentId);
  const [intervalSec, setIntervalSec] = useState(20);
  const [tick, setTick] = useState(() => Date.now());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const plan = plans.find((p) => p.planId === session.planId) ?? null;
  const onBreak = session.openBreak !== null;
  const msid = session.monitoringSessionId;
  const [nav, reloadNav] = useLoad<NavigationResponse>(() => api.navigation(), [api, session.sessionId, onBreak], 60_000);

  useEffect(() => {
    const t = setInterval(() => setTick(Date.now()), 1000);
    return () => clearInterval(t);
  }, []);

  // 진행 중이고 휴식이 아니면 카메라 측정을 이어 간다
  useEffect(() => {
    if (msid && !onBreak && !cam.running) void cam.start(msid, intervalSec);
  }, [msid, onBreak]); // 시작 조건이 바뀔 때만(간격 변경은 resume 으로 처리)

  async function act(fn: () => Promise<void>) {
    setBusy(true);
    setError(null);
    try { await fn(); } catch (e) { setError(e instanceof Error ? e.message : "처리하지 못했습니다."); } finally { setBusy(false); }
  }

  const takeBreak = (source: "MANUAL" | "SUGGESTED") => act(async () => {
    cam.pause();
    await api.startBreak(session.sessionId, source);
    if (msid) await cam.vision.updateSession(msid, "PAUSED").catch(() => undefined);
    onChanged();
  });
  const endBreak = () => act(async () => {
    if (session.openBreak) await api.endBreak(session.openBreak.breakId);
    if (msid) {
      await cam.vision.updateSession(msid, "ACTIVE").catch(() => undefined);
      cam.resume(intervalSec);
    }
    onChanged();
  });
  const finish = () => act(async () => {
    await cam.stop();
    if (msid) await cam.vision.updateSession(msid, "ENDED").catch(() => undefined);
    onFinished(await api.finishSession(session.sessionId));
  });
  const suggestion = nav.kind === "ready" ? nav.data.breakRule.suggestion : null;

  return (
    <div className={styles.grid2}>
      <div className={styles.stack}>
        <Card title={plan ? `${plan.subjectName ? `${plan.subjectName} · ` : ""}${plan.title}` : session.subjectName ?? "자유 학습"}
          extra={<span className={cx(styles.badge, onBreak ? styles["b-BREAK"] : styles["b-IN_PROGRESS"])}>{onBreak ? "휴식 중" : session.sessionType === "CLASS" ? "수업" : "자습"}</span>}>
          <div className={styles.facts}>
            <div className={styles.timer} aria-live="off">{clockOf(elapsedNet(session, tick))}</div>
            <div className={cx(styles.small, styles.muted)}>{formatHm(session.startedAt)} 시작 · 순공시간(휴식 제외)</div>
            <div className={styles.row}>
              {onBreak
                ? <button type="button" className={cx(styles.btn, styles.btnPrimary)} disabled={busy} onClick={() => void endBreak()}>휴식 끝내기</button>
                : <button type="button" className={styles.btn} disabled={busy} onClick={() => void takeBreak("MANUAL")}>휴식하기</button>}
              <button type="button" className={cx(styles.btn, styles.btnDark)} disabled={busy} onClick={() => void finish()}>학습 끝내기</button>
            </div>
            {error && <p className={styles.error} role="alert">{error}</p>}
          </div>
        </Card>
        {suggestion && !onBreak && (
          <div className={styles.suggest}>
            <strong>잠시 쉬어 갈까요?</strong>
            <span>{suggestion.message}</span>
            <div className={styles.row}>
              <button type="button" className={cx(styles.btn, styles.btnDark)} disabled={busy}
                onClick={() => void act(async () => { await api.breakDecision(session.sessionId, suggestion.trigger, "ACCEPTED"); }).then(() => takeBreak("SUGGESTED"))}>휴식하기</button>
              <button type="button" className={styles.btn} disabled={busy}
                onClick={() => void act(async () => { await api.breakDecision(session.sessionId, suggestion.trigger, "SKIPPED"); reloadNav(); })}>계속하기</button>
            </div>
          </div>
        )}
        {plan && <ProgressInput plan={plan} onSaved={onChanged} />}
      </div>
      <Card title="카메라 측정" extra={<span className={cx(styles.small, styles.muted)}>{msid ? `전송 ${cam.sent}장 · 대기 ${cam.pending}` : "측정 안 함"}</span>}>
        {!msid ? <Placeholder>카메라 없이 공부 중이에요. 공부시간·순공시간만 기록돼요.</Placeholder> : (
          <>
            <div className={styles.videoWrap}>
              <video ref={cam.videoRef} className={styles.video} muted playsInline aria-label="내 카메라 미리보기" />
              {cam.camera.kind !== "on" && (
                <div className={styles.overlay}>
                  {cam.camera.kind === "error" ? cam.camera.message : cam.camera.kind === "starting" ? "카메라 켜는 중…" : onBreak ? "휴식 중에는 측정하지 않아요" : "카메라 꺼짐"}
                </div>
              )}
              <canvas ref={cam.canvasRef} hidden />
            </div>
            <div className={styles.row} style={{ marginTop: 10 }}>
              <label className={styles.field} style={{ flexDirection: "row", alignItems: "center", gap: 8 }}>측정 간격
                <select className={styles.select} value={intervalSec} onChange={(e) => { const v = Number(e.target.value); setIntervalSec(v); if (cam.running) cam.resume(v); }}>
                  {[10, 20, 30, 60].map((v) => <option key={v} value={v}>{v}초</option>)}
                </select>
              </label>
              {cam.lastError && <span className={cx(styles.small, styles.error)}>전송 재시도 중: {cam.lastError}</span>}
            </div>
            <fieldset className={styles.checks} style={{ marginTop: 10 }}>
              <legend className={cx(styles.small, styles.muted)}>분석 입력(테스트용 — 실제 Vision 모델 연결 전)</legend>
              {CHECKS.map((c) => (
                <label key={c.key}>
                  <input type="checkbox" checked={cam.categories[c.key] === true}
                    onChange={(e) => cam.setCategories({ ...cam.categories, [c.key]: e.target.checked })} />{c.label}
                </label>
              ))}
            </fieldset>
          </>
        )}
        <SessionFocus session={session} />
      </Card>
    </div>
  );
}

function SessionFocus({ session }: { session: NavStudySessionView }) {
  const f = session.summary.focus;
  if (!f) return null;
  return (
    <p className={cx(styles.small, styles.muted)} style={{ marginTop: 10 }}>
      이번 세션 몰입률 {formatPercent(f.rate)} · 측정 비율 {formatPercent(f.coverage)} · 최장 연속 몰입 {formatDuration(f.longestStreakSeconds)}
      {f.rate === null ? " (측정이 더 쌓이면 보여 드려요)" : ""}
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
      setMsg(e instanceof Error ? e.message : "저장하지 못했습니다.");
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
        <div className={cx(styles.kpi, styles.kpiMint)}><h3>몰입률(AI 추정)</h3><div className={styles.kpiValue}>{f ? formatPercent(f.rate) : "-"}</div><div className={styles.kpiSub}>측정 비율 {f ? formatPercent(f.coverage) : "-"}</div></div>
        <div className={cx(styles.kpi, styles.kpiWhite)}><h3>최장 연속 몰입</h3><div className={styles.kpiValue}>{f ? formatDuration(f.longestStreakSeconds) : "-"}</div><div className={styles.kpiSub}>이석 {f ? `${f.absenceCount}회` : "-"}</div></div>
      </div>
      {f && (
        <p className={cx(styles.small, styles.muted)}>
          {(Object.keys(STATE_TEXT) as (keyof typeof STATE_TEXT)[]).map((k) => `${STATE_TEXT[k]} ${formatDuration(f.stateSeconds[k] ?? 0)}`).join(" · ")}
        </p>
      )}
      {!f && <EstimateNote>카메라 없이 공부해서 AI 지표는 없어요.</EstimateNote>}
    </Card>
  );
}
