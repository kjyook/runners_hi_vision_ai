"use client";

import type { BudgetKey, NavigationResponse, PlanWithEta, RoutineBlockView } from "@runners-high/contracts";
import Link from "next/link";
import { useState } from "react";
import { createStudentApi } from "../../lib/student/api";
import {
  BLOCK_TYPE_TEXT, BUDGET_TEXT, clamp01, etaText, formatDuration, formatHm, formatPercent, PLAN_STATUS_TEXT,
  progressText,
} from "../../lib/student-nav/view";
import { supervisorApiBaseUrl } from "../../lib/supervisor/api";
import styles from "./nav.module.css";
import { useStudent } from "./student-shell";
import { Card, cx, LoadView, Ring, Sparkline, useLoad } from "./ui";

/** 학생 홈(학습 내비게이션, SPEC-016 WI-05·06): 진행률·오늘 경로·휴식·집중력 가계부·현재 집중도·다음 과목 */
export function HomeView() {
  const { api } = useStudent();
  const [load, reload] = useLoad(() => api.navigation(), [api], 30_000);
  return (
    <LoadView load={load} onRetry={reload}>
      {(nav) => <Home nav={nav} reload={reload} />}
    </LoadView>
  );
}

function Home({ nav, reload }: { nav: NavigationResponse; reload: () => void }) {
  return (
    <div className={styles.homeGrid}>
      <ProgressCard nav={nav} />
      <RouteCard nav={nav} />
      <BreakCard nav={nav} reload={reload} />
      <BudgetCard nav={nav} />
      <CurrentFocusCard nav={nav} />
      <NextSubjectCard nav={nav} />
    </div>
  );
}

function ProgressCard({ nav }: { nav: NavigationResponse }) {
  const { progress, eta } = nav;
  return (
    <Card title="오늘의 학습 진행률">
      {progress.plansTotal === 0 ? (
        <div className={styles.placeholder}>
          <p>오늘 등록한 학습 계획이 없어요.</p>
          <Link href="/student/navigation" className={cx(styles.btn, styles.btnPrimary)} style={{ display: "inline-grid", placeItems: "center" }}>계획 만들기</Link>
        </div>
      ) : (
        <div className={styles.ringWrap}>
          <Ring value={progress.rate} label="전체 진행률" />
          <div className={styles.facts}>
            <div>
              <div className={styles.factLabel}>남은 학습 범위</div>
              <div className={styles.factValue}>{progress.remainingPlans} / {progress.plansTotal}개 계획</div>
              <div className={styles.bar} aria-hidden="true"><span style={{ width: `${clamp01(progress.rate) * 100}%` }} /></div>
            </div>
            <div>
              <div className={styles.factLabel}>예상 완료 시간 <span className={cx(styles.badge, styles["b-ESTIMATE"])}>추정</span></div>
              <div className={styles.factValue}>{progress.remainingPlans === 0 ? "모두 완료!" : eta.seconds === null ? "추정 불가" : `약 ${formatDuration(eta.seconds)}`}</div>
              {progress.remainingPlans > 0 && eta.lowSeconds !== null && eta.highSeconds !== null && eta.lowSeconds !== eta.highSeconds && (
                <div className={cx(styles.small, styles.muted)}>범위 {formatDuration(eta.lowSeconds)} ~ {formatDuration(eta.highSeconds)}</div>
              )}
              {eta.finishAt && progress.remainingPlans > 0 && (
                <div className={cx(styles.muted, styles.small)}>
                  {formatHm(eta.finishAt)} 쯤 끝나요{eta.plannedBreakSeconds > 0 ? ` (휴식 ${formatDuration(eta.plannedBreakSeconds)} 포함)` : ""}
                  {eta.unestimatedPlans > 0 ? ` · 추정 불가 ${eta.unestimatedPlans}개 제외` : ""}
                </div>
              )}
              {eta.plannedBreakSeconds > 0 && progress.remainingPlans > 0 && (
                <span className={styles.estimate}>{nav.breakRule.blockMinutes}분마다 {nav.breakRule.breakMinutes}분 쉬면 더 오래 집중해요</span>
              )}
            </div>
          </div>
        </div>
      )}
    </Card>
  );
}

function routeFromPlans(plans: readonly PlanWithEta[]) {
  return plans.map((p) => ({
    key: `p-${p.plan.planId}`,
    time: p.eta?.seconds != null ? etaText(p.eta.seconds, null, null) : "-",
    title: p.plan.subjectName ?? p.plan.title,
    sub: `${p.plan.title} · ${progressText(p.plan.completedAmount, p.plan.targetAmount, p.plan.unit)}`,
    status: PLAN_STATUS_TEXT[p.plan.status],
    type: "STUDY" as const,
    done: p.plan.status === "DONE",
  }));
}

function routeFromBlocks(blocks: readonly RoutineBlockView[]) {
  return blocks.map((b) => ({
    key: `b-${b.blockId}`,
    time: `${formatHm(b.startsAt)} - ${formatHm(b.endsAt)}`,
    title: b.type === "BREAK" ? (b.label ?? "휴식") : b.subjectName ?? b.planTitle ?? BLOCK_TYPE_TEXT[b.type],
    sub: b.type === "BREAK" ? "스트레칭·물 마시기" : `${b.planTitle ?? ""}${b.label ? ` · ${b.label}` : ""}`,
    status: b.status === "DONE" ? "완료" : b.status === "SKIPPED" ? "건너뜀" : BLOCK_TYPE_TEXT[b.type],
    type: b.type,
    done: b.status === "DONE",
  }));
}

function RouteCard({ nav }: { nav: NavigationResponse }) {
  const items = nav.routine && nav.routine.blocks.length > 0 ? routeFromBlocks(nav.routine.blocks) : routeFromPlans(nav.plans);
  return (
    <Card title="오늘의 학습 경로" extra={<Link href="/student/navigation" className={cx(styles.small, styles.muted)}>전체 보기 ›</Link>}>
      {items.length === 0 ? <p className={styles.placeholder}>오늘 경로가 없어요. 계획·루틴 화면에서 만들어 보세요.</p> : (
        <ol className={styles.route}>
          {items.slice(0, 6).map((it) => (
            <li key={it.key} className={styles.routeItem} data-type={it.type} data-status={it.done ? "DONE" : undefined}>
              <span className={styles.routeTime}>{it.time}</span>
              <span><span className={styles.routeTitle}>{it.title}</span><br /><span className={styles.routeSub}>{it.sub}</span></span>
              <span className={cx(styles.badge, it.type === "BREAK" ? styles["b-BREAK"] : it.type === "REVIEW" ? styles["b-REVIEW"] : it.done ? styles["b-DONE"] : styles["b-PLANNED"])}>{it.status}</span>
            </li>
          ))}
        </ol>
      )}
      {!nav.routine && nav.plans.length > 0 && <p className={cx(styles.small, styles.muted)}>시간 배치는 계획·루틴 화면에서 "루틴 만들기"로 만들 수 있어요.</p>}
    </Card>
  );
}

function BreakCard({ nav, reload }: { nav: NavigationResponse; reload: () => void }) {
  const { api, token } = useStudent();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const s = nav.session;
  const suggestion = nav.breakRule.suggestion;

  async function decide(accept: boolean) {
    if (!s || !suggestion) return;
    setBusy(true);
    setError(null);
    try {
      await api.breakDecision(s.sessionId, suggestion.trigger, accept ? "ACCEPTED" : "SKIPPED");
      if (accept) {
        await api.startBreak(s.sessionId, "SUGGESTED");
        if (s.monitoringSessionId) {
          // 감독관 판정도 휴식으로 알린다(기존 세션 API). 카메라 세션이 아직 없으면 무시
          await createStudentApi(supervisorApiBaseUrl(), token).updateSession(s.monitoringSessionId, "PAUSED").catch(() => undefined);
        }
      }
      reload();
    } catch (e) {
      setError(e instanceof Error ? e.message : "처리하지 못했습니다.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card title="휴식 추천">
      {!s ? (
        <div className={styles.suggest} style={{ background: "#f4f5fa" }}>
          <strong>학습 세션이 없어요.</strong>
          <span className={styles.muted}>학습을 시작하면 {nav.breakRule.blockMinutes}분마다 휴식을 제안해 드려요.</span>
          <Link href="/student/study" className={cx(styles.btn, styles.btnDark)} style={{ display: "grid", placeItems: "center" }}>학습 시작하기</Link>
        </div>
      ) : s.openBreak ? (
        <div className={styles.suggest} style={{ background: "#e8f0ff" }}>
          <strong>휴식 중이에요 ({formatHm(s.openBreak.startedAt)}부터)</strong>
          <Link href="/student/study" className={cx(styles.btn, styles.btnDark)} style={{ display: "grid", placeItems: "center" }}>학습 화면으로</Link>
        </div>
      ) : suggestion ? (
        <div className={styles.suggest}>
          <strong>지금은 잠시 쉬어갈 시간이에요.</strong>
          <span>{suggestion.message}</span>
          <div className={styles.row}>
            <button type="button" className={cx(styles.btn, styles.btnDark)} disabled={busy} onClick={() => void decide(true)}>{nav.breakRule.breakMinutes}분 휴식하기</button>
            <button type="button" className={styles.btn} disabled={busy} onClick={() => void decide(false)}>지금은 계속하기</button>
          </div>
        </div>
      ) : (
        <div className={styles.suggest} style={{ background: "#e1f6f0" }}>
          <strong>좋은 흐름이에요.</strong>
          <span className={styles.muted}>마지막 휴식 뒤 {formatDuration(nav.breakRule.netSinceBreakSeconds)} 공부했어요. {nav.breakRule.blockMinutes}분이 되면 휴식을 제안할게요.</span>
        </div>
      )}
      {error && <p className={styles.error} role="alert">{error}</p>}
      <p className={cx(styles.small, styles.muted)}>휴식은 직접 고를 수 있고, 건너뛰어도 불이익은 없어요.</p>
    </Card>
  );
}

const BUDGET_COLOR: Record<BudgetKey, string> = {
  FOCUSED: "#2bb673", BREAK: "#7c6cf0", PHONE_USAGE: "#f5c451", LYING_DOWN: "#ec7b8f", ABSENCE: "#ec7b8f",
  UNDETERMINED: "#c9ccd8", MISSING: "#e4e6ee",
};

function BudgetCard({ nav }: { nav: NavigationResponse }) {
  const { budget } = nav;
  const items = budget.items.filter((i) => i.key !== "MISSING" || i.seconds > 0);
  const total = items.reduce((a, b) => a + b.seconds, 0);
  const focused = budget.items.find((i) => i.key === "FOCUSED")?.seconds ?? 0;
  const net = budget.cameraNetSeconds;
  return (
    <Card title="집중력 가계부" extra={<span className={cx(styles.small, styles.muted)}>오늘 · AI 추정</span>}>
      {total === 0 ? <p className={cx(styles.placeholder, styles.cardFill)}>오늘 카메라로 측정한 학습 기록이 없어요.</p> : (
        <div className={styles.ringWrap} style={{ alignItems: "center", flex: 1, flexWrap: "nowrap" }}>
          <div style={{ textAlign: "center" }}>
            <div className={styles.factLabel}>오늘의 집중력 예산</div>
            <Ring value={net > 0 ? focused / net : null} label={`${(focused / 3600).toFixed(1)} / ${(net / 3600).toFixed(1)}h`} color="#1fae8c" size={130} />
            <span className={styles.estimate}>몰입 {formatDuration(focused)}</span>
          </div>
          <div style={{ flex: 1, minWidth: 240 }}>
            <div className={styles.factLabel} style={{ marginBottom: 6 }}>오늘의 지출 내역</div>
            <table className={styles.table}>
              <thead><tr><th>항목</th><th className={styles.num}>시간</th><th className={styles.num}>비율</th></tr></thead>
              <tbody>
                {items.map((it) => (
                  <tr key={it.key}>
                    <td>{BUDGET_TEXT[it.key]}</td>
                    <td className={styles.num}>{formatDuration(it.seconds)}</td>
                    <td style={{ width: "40%" }}>
                      <div className={styles.row} style={{ flexWrap: "nowrap" }}>
                        <span className={styles.bar} style={{ flex: 1, color: BUDGET_COLOR[it.key] }}><span style={{ width: `${total ? (it.seconds / total) * 100 : 0}%`, background: BUDGET_COLOR[it.key] }} /></span>
                        <span className={cx(styles.small, styles.num)}>{total ? Math.round((it.seconds / total) * 100) : 0}%</span>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}
      <p className={cx(styles.small, styles.muted)}>폰 사용·이석은 AI 가 자세로 추정한 시간이에요. 평가에 쓰이지 않아요.</p>
    </Card>
  );
}

function sayingOf(rate: number | null): string {
  if (rate === null) return "측정이 쌓이면 오늘의 흐름을 알려 드릴게요.";
  if (rate >= 0.75) return "“지금 아주 잘하고 있어요. 이 흐름을 이어 가요.”";
  if (rate >= 0.5) return "“지금도 충분히 잘하고 있어요. 조금만 더, 원하는 곳에 가까워질 거예요.”";
  return "“잠깐 쉬어 가도 괜찮아요. 짧은 휴식 뒤 다시 시작해 봐요.”";
}

function CurrentFocusCard({ nav }: { nav: NavigationResponse }) {
  const { api, today } = useStudent();
  const [load] = useLoad(() => api.daily(today), [api, today, nav.serverTime]);
  const f = nav.currentFocus;
  const level = f?.rate == null ? null : f.rate >= 0.75 ? "좋음" : f.rate >= 0.5 ? "보통" : "낮음";
  const hours = load.kind === "ready" ? load.data.hourly.filter((h) => h.determinateFrames > 0) : [];
  const avg = load.kind === "ready" ? load.data.focus.rate : null;
  return (
    <Card title="현재 집중도" extra={<span className={cx(styles.small, styles.muted)}>최근 {f?.windowMinutes ?? 20}분 · AI 추정</span>}>
      <div className={styles.cardFill} style={{ justifyContent: "flex-start", gap: 10 }}>
        {hours.length >= 2 ? <Sparkline values={hours.map((h) => h.focusRate)} /> : <p className={cx(styles.small, styles.muted)}>시간대별 추이는 측정이 2시간 이상 쌓이면 보여 드려요.</p>}
        <div className={styles.row}>
          {level && <span className={cx(styles.badge, level === "좋음" ? styles["b-GOOD"] : level === "낮음" ? styles["b-WARN"] : styles["b-PLANNED"])}>{level}</span>}
          <span>지금 <b>{f ? formatPercent(f.rate) : "-"}</b></span>
          <span className={styles.muted}>· 오늘 평균 집중도 <b>{formatPercent(avg)}</b></span>
        </div>
        {!f && <p className={cx(styles.small, styles.muted)}>카메라를 켜고 학습 중일 때 현재 값을 보여 드려요.</p>}
        <div className={styles.quote}><b>☀ 오늘의 한마디</b><br />{sayingOf(f?.rate ?? avg)}</div>
      </div>
    </Card>
  );
}

const DIFF: Record<number, string> = { 1: "쉬움", 2: "보통", 3: "어려움" };

/** 경로 재탐색(정적 제안): 집중이 떨어지면 남은 계획 중 더 쉬운 과목을 제안한다. 바꿀지는 학생이 고른다 */
function NextSubjectCard({ nav }: { nav: NavigationResponse }) {
  const plans = nav.plans;
  const hasSession = nav.session !== null;
  const [dismissed, setDismissed] = useState(false);
  const current = nav.session?.planId != null ? plans.find((p) => p.plan.planId === nav.session?.planId) ?? null : null;
  const focus = nav.currentFocus;
  const dropped = focus?.rate != null && (focus.rate < 0.5 || (focus.baseRate != null && focus.rate <= focus.baseRate - 0.2));
  const open = plans.filter((p) => p.plan.status !== "DONE" && p.plan.status !== "SKIPPED" && p.plan.planId !== current?.plan.planId);
  const easier = [...open].sort((a, b) => (a.plan.difficulty ?? 2) - (b.plan.difficulty ?? 2))[0];
  const rec = dropped ? easier : open[0];
  const name = (p: PlanWithEta) => `${p.plan.subjectName ?? p.plan.title}`;
  return (
    <Card title={<>경로 재탐색 <span className={cx(styles.badge, styles["b-GOLDEN"])}>Beta</span></>}>
      <div className={styles.cardFill} style={{ justifyContent: "flex-start", gap: 10 }}>
        {!rec || dismissed ? <p className={styles.placeholder}>{dismissed ? "다음에 다시 제안할게요." : "남은 계획이 없어요. 수고했어요!"}</p> : (
          <>
            <p className={styles.muted} style={{ margin: 0 }}>{dropped ? "몰입도가 떨어져서, 더 쉬운 과목으로 경로를 바꾸는 것을 제안해요." : "다음에 하면 좋은 과목이에요."}</p>
            <div className={styles.reroute}>
              <div><span className={styles.muted}>현재:</span><b>{current ? name(current) : hasSession ? "자유 학습" : "학습 전"}</b>{current?.plan.difficulty ? <span className={styles.muted}>({DIFF[current.plan.difficulty]})</span> : null}</div>
              <div className={styles.muted} style={{ justifyContent: "center" }}>↓</div>
              <div className={styles.rerouteRec}><span className={styles.muted}>추천:</span><b>{name(rec)}</b>{rec.plan.difficulty ? <span className={styles.muted}>({DIFF[rec.plan.difficulty]})</span> : null}</div>
            </div>
            <div className={styles.row}>
              <Link href={`/student/study?planId=${rec.plan.planId}`} className={cx(styles.btn, styles.btnDark)}>경로 변경하기</Link>
              <button type="button" className={styles.btn} onClick={() => setDismissed(true)}>다음에 하기</button>
            </div>
          </>
        )}
      </div>
      <p className={cx(styles.small, styles.muted)}>ⓘ 추천은 참고 지표이며, 과목 선택을 강제하지 않습니다.</p>
    </Card>
  );
}
