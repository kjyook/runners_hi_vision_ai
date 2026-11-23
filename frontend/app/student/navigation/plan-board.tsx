"use client";

import type { PlanStatus, PlanUnit, RoutineBlockView, RoutineView, StudyPlanView, SubjectView } from "@runners-high/contracts";
import { PLAN_UNITS } from "@runners-high/contracts";
import Link from "next/link";
import { useState, type FormEvent } from "react";
import { StudentNavError } from "../../../lib/student-nav/api";
import {
  addDays, BLOCK_TYPE_TEXT, formatDateLabel, formatHm, PLAN_STATUS_TEXT, progressText, UNIT_TEXT, ZONE,
} from "../../../lib/student-nav/view";
import styles from "../nav.module.css";
import { useStudent } from "../student-shell";
import { Card, cx, EstimateNote, LoadView, Placeholder, useLoad } from "../ui";

const DIFFICULTY_TEXT: Record<number, string> = { 1: "쉬움", 2: "보통", 3: "어려움" };

/** 학습 계획·루틴(SPEC-005 WI-05·06): 날짜별 계획 CRUD·상태 변경, 규칙 기반 루틴 생성·수정 */
export function PlanBoard() {
  const { api, today } = useStudent();
  const [date, setDate] = useState(today);
  const [load, reload] = useLoad(async () => {
    const [plans, subjects, routine] = await Promise.all([api.plans(date), api.subjects(), api.routine(date)]);
    return { plans, subjects, routine: routine.routine };
  }, [api, date]);

  return (
    <>
      <div className={styles.row}>
        <div className={styles.dateNav}>
          <button type="button" className={styles.iconBtn} aria-label="전날" onClick={() => setDate(addDays(date, -1))}>‹</button>
          <strong>{formatDateLabel(date)}</strong>
          <button type="button" className={styles.iconBtn} aria-label="다음날" onClick={() => setDate(addDays(date, 1))}>›</button>
        </div>
        {date !== today && <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => setDate(today)}>오늘</button>}
      </div>
      <LoadView load={load} onRetry={reload}>
        {(d) => (
          <div className={styles.grid2}>
            <div className={styles.stack}>
              <PlanForm date={date} subjects={d.subjects} onCreated={reload} />
              <PlanList plans={d.plans} subjects={d.subjects} onChanged={reload} />
            </div>
            <RoutineCard date={date} routine={d.routine} hasPlans={d.plans.length > 0} onChanged={reload} />
          </div>
        )}
      </LoadView>
    </>
  );
}

function PlanForm({ date, subjects, onCreated }: { date: string; subjects: SubjectView[]; onCreated: () => void }) {
  const { api } = useStudent();
  const [title, setTitle] = useState("");
  const [subjectId, setSubjectId] = useState<number | "">("");
  const [target, setTarget] = useState("");
  const [unit, setUnit] = useState<PlanUnit>("PROBLEM");
  const [difficulty, setDifficulty] = useState(2);
  const [minutes, setMinutes] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(e: FormEvent) {
    e.preventDefault();
    if (!title.trim()) { setError("할 일을 입력하세요."); return; }
    setBusy(true);
    setError(null);
    try {
      await api.createPlan({
        title: title.trim(), planDate: date, subjectId: subjectId === "" ? null : subjectId,
        targetAmount: target ? Number(target) : null, unit: target ? unit : null, difficulty,
        expectedMinutes: minutes ? Number(minutes) : null,
      });
      setTitle(""); setTarget(""); setMinutes("");
      onCreated();
    } catch (err) {
      setError(err instanceof Error ? err.message : "추가하지 못했습니다.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card title="계획 추가">
      <form className={styles.formGrid} onSubmit={submit}>
        <label className={styles.field} style={{ gridColumn: "1 / -1" }}>할 일
          <input className={styles.input} value={title} maxLength={100} onChange={(e) => setTitle(e.target.value)} placeholder="예: 수학 문제집 3단원" />
        </label>
        <label className={styles.field}>과목
          <select className={styles.select} value={subjectId} onChange={(e) => setSubjectId(e.target.value ? Number(e.target.value) : "")}>
            <option value="">미지정</option>
            {subjects.map((s) => <option key={s.subjectId} value={s.subjectId}>{s.name}</option>)}
          </select>
        </label>
        <label className={styles.field}>목표 수량
          <input className={styles.input} type="number" min={1} max={100000} value={target} onChange={(e) => setTarget(e.target.value)} placeholder="예: 30" />
        </label>
        <label className={styles.field}>단위
          <select className={styles.select} value={unit} onChange={(e) => setUnit(e.target.value as PlanUnit)} disabled={!target}>
            {PLAN_UNITS.map((u) => <option key={u} value={u}>{UNIT_TEXT[u]}</option>)}
          </select>
        </label>
        <label className={styles.field}>난이도
          <select className={styles.select} value={difficulty} onChange={(e) => setDifficulty(Number(e.target.value))}>
            {[1, 2, 3].map((v) => <option key={v} value={v}>{DIFFICULTY_TEXT[v]}</option>)}
          </select>
        </label>
        <label className={styles.field}>예상 시간(분)
          <input className={styles.input} type="number" min={1} max={1440} value={minutes} onChange={(e) => setMinutes(e.target.value)} placeholder="선택" />
        </label>
        <button type="submit" className={cx(styles.btn, styles.btnPrimary)} disabled={busy}>추가</button>
      </form>
      {error && <p className={styles.error} role="alert">{error}</p>}
    </Card>
  );
}

function PlanList({ plans, subjects, onChanged }: { plans: StudyPlanView[]; subjects: SubjectView[]; onChanged: () => void }) {
  const { api } = useStudent();
  const [error, setError] = useState<string | null>(null);
  const [editing, setEditing] = useState<number | null>(null);

  async function run(fn: () => Promise<unknown>) {
    setError(null);
    try { await fn(); onChanged(); } catch (e) { setError(e instanceof Error ? e.message : "처리하지 못했습니다."); }
  }
  const setStatus = (p: StudyPlanView, status: PlanStatus) => run(() => api.updatePlan(p.planId, { status }));

  return (
    <Card title="학습 계획" extra={<span className={cx(styles.small, styles.muted)}>{plans.filter((p) => p.status === "DONE").length} / {plans.length} 완료</span>}>
      {error && <p className={styles.error} role="alert">{error}</p>}
      {plans.length === 0 ? <Placeholder>이 날짜의 계획이 없어요.</Placeholder> : (
        <div className={styles.planList}>
          {plans.map((p) => (
            <div key={p.planId} className={styles.planItem}>
              <div>
                <h3>{p.title}</h3>
                <div className={styles.planMeta}>
                  <span className={cx(styles.badge, styles[`b-${p.status}`])}>{PLAN_STATUS_TEXT[p.status]}</span>
                  {p.subjectName && <span>{p.subjectName}</span>}
                  <span>{progressText(p.completedAmount, p.targetAmount, p.unit)}</span>
                  {p.difficulty && <span>난이도 {DIFFICULTY_TEXT[p.difficulty]}</span>}
                  {p.expectedMinutes && <span>예상 {p.expectedMinutes}분</span>}
                </div>
              </div>
              <div className={styles.planActions}>
                {p.status !== "DONE" && <Link className={cx(styles.btn, styles.btnSm)} style={{ display: "inline-grid", placeItems: "center" }} href={`/student/study?planId=${p.planId}`}>학습</Link>}
                {p.status !== "DONE" && <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void setStatus(p, "DONE")}>완료</button>}
                {p.status !== "SKIPPED" && p.status !== "DONE" && <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void setStatus(p, "SKIPPED")}>건너뛰기</button>}
                {(p.status === "DONE" || p.status === "SKIPPED") && <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void setStatus(p, "PLANNED")}>되돌리기</button>}
                <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => setEditing(editing === p.planId ? null : p.planId)}>수정</button>
                <button type="button" className={cx(styles.btn, styles.btnSm, styles.btnDanger)}
                  onClick={() => { if (window.confirm(`"${p.title}" 계획을 지울까요?`)) void run(() => api.deletePlan(p.planId)); }}>삭제</button>
              </div>
              {editing === p.planId && (
                <PlanEdit plan={p} subjects={subjects} onDone={() => { setEditing(null); onChanged(); }} onError={setError} />
              )}
            </div>
          ))}
        </div>
      )}
    </Card>
  );
}

function PlanEdit({ plan, subjects, onDone, onError }: { plan: StudyPlanView; subjects: SubjectView[]; onDone: () => void; onError: (m: string) => void }) {
  const { api } = useStudent();
  const [title, setTitle] = useState(plan.title);
  const [subjectId, setSubjectId] = useState<number | "">(plan.subjectId ?? "");
  const [target, setTarget] = useState(plan.targetAmount ? String(plan.targetAmount) : "");
  const [unit, setUnit] = useState<PlanUnit>(plan.unit ?? "PROBLEM");
  const [minutes, setMinutes] = useState(plan.expectedMinutes ? String(plan.expectedMinutes) : "");
  async function save(e: FormEvent) {
    e.preventDefault();
    try {
      await api.updatePlan(plan.planId, {
        title: title.trim() || undefined, subjectId: subjectId === "" ? undefined : subjectId,
        targetAmount: target ? Number(target) : undefined, unit: target ? unit : undefined,
        expectedMinutes: minutes ? Number(minutes) : undefined,
      });
      onDone();
    } catch (err) {
      onError(err instanceof Error ? err.message : "수정하지 못했습니다.");
    }
  }
  return (
    <form className={styles.formGrid} style={{ gridColumn: "1 / -1" }} onSubmit={save}>
      <label className={styles.field}>할 일<input className={styles.input} value={title} maxLength={100} onChange={(e) => setTitle(e.target.value)} /></label>
      <label className={styles.field}>과목
        <select className={styles.select} value={subjectId} onChange={(e) => setSubjectId(e.target.value ? Number(e.target.value) : "")}>
          <option value="">그대로</option>
          {subjects.map((s) => <option key={s.subjectId} value={s.subjectId}>{s.name}</option>)}
        </select>
      </label>
      <label className={styles.field}>목표 수량<input className={styles.input} type="number" min={1} value={target} onChange={(e) => setTarget(e.target.value)} /></label>
      <label className={styles.field}>단위
        <select className={styles.select} value={unit} onChange={(e) => setUnit(e.target.value as PlanUnit)}>
          {PLAN_UNITS.map((u) => <option key={u} value={u}>{UNIT_TEXT[u]}</option>)}
        </select>
      </label>
      <label className={styles.field}>예상 시간(분)<input className={styles.input} type="number" min={1} value={minutes} onChange={(e) => setMinutes(e.target.value)} /></label>
      <button type="submit" className={cx(styles.btn, styles.btnPrimary, styles.btnSm)}>저장</button>
    </form>
  );
}

/** "HH:mm" 을 그 날짜(서울)의 ISO 시각으로 */
function kstIso(date: string, hm: string): string {
  return new Date(`${date}T${hm}:00+09:00`).toISOString();
}
function hmOf(iso: string): string {
  return new Intl.DateTimeFormat("en-GB", { timeZone: ZONE, hour: "2-digit", minute: "2-digit", hour12: false }).format(new Date(iso));
}

function RoutineCard({ date, routine, hasPlans, onChanged }: { date: string; routine: RoutineView | null; hasPlans: boolean; onChanged: () => void }) {
  const { api } = useStudent();
  const [error, setError] = useState<{ message: string; noAvailability: boolean } | null>(null);
  const [busy, setBusy] = useState(false);

  async function generate() {
    if (routine && !window.confirm("지금 루틴을 새로 만든 루틴으로 바꿀까요? 직접 고친 내용은 사라져요.")) return;
    setBusy(true);
    setError(null);
    try {
      await api.generateRoutine(date);
      onChanged();
    } catch (e) {
      setError({ message: e instanceof Error ? e.message : "만들지 못했습니다.", noAvailability: e instanceof StudentNavError && e.code === "NO_AVAILABILITY" });
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card title={<>오늘의 루틴 <span className={cx(styles.small, styles.muted)}>({routine?.generatedBy === "EDITED" ? "직접 수정함" : "자동 생성"})</span></>}
      extra={<button type="button" className={cx(styles.btn, styles.btnSm, styles.btnPrimary)} disabled={busy || !hasPlans} onClick={() => void generate()}>{routine ? "다시 만들기" : "루틴 만들기"}</button>}>
      <p className={cx(styles.small, styles.muted)} style={{ marginTop: 0 }}>
        공부 가능 시간·계획 난이도·시간대별 과거 몰입 경향으로 어려운 과목을 집중이 잘 되는 시간에 먼저 배치해요. 블록은 직접 고칠 수 있어요.
      </p>
      {error && (
        <p className={styles.error} role="alert">
          {error.message} {error.noAvailability && <Link href="/student/settings">공부 가능 시간 입력하기 ›</Link>}
        </p>
      )}
      {!hasPlans && <Placeholder>계획을 먼저 추가하세요.</Placeholder>}
      {routine && routine.blocks.length === 0 && <Placeholder>가능 시간 안에 넣을 블록이 없어요.</Placeholder>}
      {routine && routine.blocks.length > 0 && (
        <ol className={styles.route}>
          {routine.blocks.map((b) => <BlockRow key={b.blockId} date={date} block={b} onChanged={onChanged} onError={(m) => setError({ message: m, noAvailability: false })} />)}
        </ol>
      )}
      <EstimateNote>골든타임 표시는 최근 4주 같은 요일 유형의 과거 경향이에요. 예측 확률이 아니에요.</EstimateNote>
    </Card>
  );
}

function BlockRow({ date, block, onChanged, onError }: { date: string; block: RoutineBlockView; onChanged: () => void; onError: (m: string) => void }) {
  const { api } = useStudent();
  const [edit, setEdit] = useState(false);
  const [start, setStart] = useState(hmOf(block.startsAt));
  const [end, setEnd] = useState(hmOf(block.endsAt));
  async function patch(body: { startsAt?: string; endsAt?: string; status?: string }) {
    try { await api.updateBlock(block.blockId, body); setEdit(false); onChanged(); } catch (e) { onError(e instanceof Error ? e.message : "수정하지 못했습니다."); }
  }
  const golden = block.label?.includes("집중이 가장");
  return (
    <li className={styles.routeItem} data-type={block.type} data-status={block.status}>
      <span className={styles.routeTime}>{formatHm(block.startsAt)} - {formatHm(block.endsAt)}</span>
      <span>
        <span className={styles.routeTitle}>{block.type === "BREAK" ? block.label ?? "휴식" : block.subjectName ?? block.planTitle ?? BLOCK_TYPE_TEXT[block.type]}</span>
        <br /><span className={styles.routeSub}>{block.type === "STUDY" ? `${block.planTitle ?? ""} · ${block.label ?? ""}` : block.type === "REVIEW" ? block.label : "스트레칭·물 마시기"}</span>
        {edit && (
          <span className={styles.row} style={{ marginTop: 6 }}>
            <input className={styles.input} type="time" value={start} onChange={(e) => setStart(e.target.value)} aria-label="시작" />
            <input className={styles.input} type="time" value={end} onChange={(e) => setEnd(e.target.value)} aria-label="끝" />
            <button type="button" className={cx(styles.btn, styles.btnSm, styles.btnPrimary)} onClick={() => void patch({ startsAt: kstIso(date, start), endsAt: kstIso(date, end) })}>저장</button>
          </span>
        )}
      </span>
      <span className={styles.planActions}>
        <span className={cx(styles.badge, block.type === "BREAK" ? styles["b-BREAK"] : block.type === "REVIEW" ? styles["b-REVIEW"] : golden ? styles["b-GOLDEN"] : styles["b-PLANNED"])}>
          {block.status === "DONE" ? "완료" : block.status === "SKIPPED" ? "건너뜀" : golden ? "골든타임" : BLOCK_TYPE_TEXT[block.type]}
        </span>
        {block.type === "BREAK" ? null : block.status === "PLANNED"
          ? <>
            <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void patch({ status: "DONE" })}>완료</button>
            <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void patch({ status: "SKIPPED" })}>건너뛰기</button>
          </>
          : <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void patch({ status: "PLANNED" })}>되돌리기</button>}
        <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => setEdit(!edit)}>시간</button>
      </span>
    </li>
  );
}
