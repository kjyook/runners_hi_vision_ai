"use client";

import type { MonthlyReport, SubjectMonthView } from "@runners-high/contracts";
import { useState } from "react";
import { addMonths, clamp01, formatDuration, formatPercent, monthOf, WEEKDAY_TEXT } from "../../../lib/student-nav/view";
import styles from "../nav.module.css";
import { useStudent } from "../student-shell";
import { BarChart, Card, cx, EstimateNote, LoadView, Placeholder, ReportTabs, useLoad } from "../ui";

const SUBJECT_COLORS = ["#5b4fe0", "#3e7bfa", "#1fae8c", "#d9467f", "#b98200", "#7c5ce6", "#6b7280"];

/** 월간 학습 통계(SPEC-017 WI-08): 달력·과목별 시간·비율·목표 대비·주별 추이·개선 사항 */
export function MonthlyView() {
  const { api, today } = useStudent();
  const thisMonth = monthOf(today);
  const [month, setMonth] = useState(thisMonth);
  const [load, reload] = useLoad(() => api.monthly(month), [api, month]);
  return (
    <>
      <ReportTabs active="monthly">
        <div className={styles.dateNav}>
          <button type="button" className={styles.iconBtn} aria-label="지난달" onClick={() => setMonth(addMonths(month, -1))}>‹</button>
          <strong>{month.replace("-", "년 ")}월</strong>
          <button type="button" className={styles.iconBtn} aria-label="다음 달" disabled={month >= thisMonth} onClick={() => setMonth(addMonths(month, 1))}>›</button>
        </div>
      </ReportTabs>
      <LoadView load={load} onRetry={reload}>{(r) => <Monthly report={r} today={today} />}</LoadView>
    </>
  );
}

function Monthly({ report: r, today }: { report: MonthlyReport; today: string }) {
  const firstDow = (() => {
    const [y = 1970, m = 1] = r.month.split("-").map(Number);
    const d = new Date(Date.UTC(y, m - 1, 1)).getUTCDay();
    return d === 0 ? 6 : d - 1;
  })();
  const maxNet = Math.max(1, ...r.calendar.map((c) => c.netStudySeconds));
  return (
    <>
      <div className={cx(styles.kpis, styles.kpis5)}>
        <div className={styles.kpi}><h3>총 공부시간</h3><div className={styles.kpiValue}>{formatDuration(r.studySeconds)}</div></div>
        <div className={cx(styles.kpi, styles.kpiPurple)}><h3>총 순공시간</h3><div className={styles.kpiValue}>{formatDuration(r.netStudySeconds)}</div></div>
        <div className={cx(styles.kpi, styles.kpiMint)}><h3>공부한 날</h3><div className={styles.kpiValue}>{r.studyDays}일</div></div>
        <div className={cx(styles.kpi, styles.kpiWhite)}><h3>계획 달성</h3><div className={styles.kpiValue}>{r.plansDone} <small>/ {r.plansTotal}</small></div></div>
        <div className={cx(styles.kpi, styles.kpiWhite)}><h3>몰입률(AI 추정)</h3><div className={styles.kpiValue}>{formatPercent(r.focusRate)}</div></div>
      </div>
      <div className={styles.grid2}>
        <Card title="월간 학습 현황">
          <div className={styles.calendar}>
            {WEEKDAY_TEXT.map((d) => <div key={d} className={styles.calHead}>{d}</div>)}
            {Array.from({ length: firstDow }, (_, i) => <div key={`e${i}`} className={cx(styles.calDay, styles.calEmpty)} />)}
            {r.calendar.map((c) => (
              <div key={c.date} className={cx(styles.calDay, c.date === today && styles.calToday)}
                style={{ background: c.netStudySeconds > 0 ? `rgba(91, 79, 224, ${(0.08 + 0.4 * (c.netStudySeconds / maxNet)).toFixed(2)})` : undefined }}>
                <b>{Number(c.date.slice(8))}</b>
                {c.studySeconds > 0 && <span>{formatDuration(c.netStudySeconds)}</span>}
                {c.plansTotal > 0 && <span className={styles.muted}>계획 {c.plansDone}/{c.plansTotal}</span>}
              </div>
            ))}
          </div>
          <p className={cx(styles.small, styles.muted)}>칸 색이 진할수록 순공시간이 길어요.</p>
        </Card>
        <Card title="과목별 학습 비율">
          {r.subjects.length === 0 ? <Placeholder>과목별 기록이 없어요.</Placeholder> : (
            <>
              <div className={styles.bar} style={{ height: 18, display: "flex" }} role="img" aria-label="과목별 순공시간 비율">
                {r.subjects.map((s, i) => (
                  <span key={s.subjectId ?? "none"} title={`${s.name ?? "과목 미지정"} ${formatPercent(s.share)}`}
                    style={{ width: `${clamp01(s.share) * 100}%`, background: SUBJECT_COLORS[i % SUBJECT_COLORS.length], borderRadius: 0 }} />
                ))}
              </div>
              <div className={styles.legend} style={{ marginTop: 10 }}>
                {r.subjects.map((s, i) => <span key={s.subjectId ?? "none"}><i style={{ background: SUBJECT_COLORS[i % SUBJECT_COLORS.length] }} />{s.name ?? "과목 미지정"} {formatPercent(s.share)}</span>)}
              </div>
              <BarChart height={180} labels={r.subjects.map((s) => s.name ?? "미지정")}
                series={[{ key: "net", label: "순공시간", color: "#5b4fe0", values: r.subjects.map((s) => s.netStudySeconds) }]} />
            </>
          )}
        </Card>
      </div>
      <div className={styles.grid2}>
        <Card title="과목별 목표 대비 순공·추이">
          {r.subjects.length === 0 ? <Placeholder>기록이 없어요.</Placeholder> : (
            <div className={styles.tableWrap}>
              <table className={styles.table}>
                <thead><tr><th>과목</th><th className={styles.num}>순공시간</th><th className={styles.num}>계획 예상</th><th className={styles.num}>목표 대비</th><th className={styles.num}>몰입률</th><th>주별 순공</th></tr></thead>
                <tbody>
                  {r.subjects.map((s) => (
                    <tr key={s.subjectId ?? "none"}>
                      <td>{s.name ?? "과목 미지정"}</td>
                      <td className={styles.num}>{formatDuration(s.netStudySeconds)}</td>
                      <td className={styles.num}>{s.plannedSeconds > 0 ? formatDuration(s.plannedSeconds) : "-"}</td>
                      <td className={styles.num}>{formatPercent(s.targetRatio)}</td>
                      <td className={styles.num}>{formatPercent(s.focusRate)}</td>
                      <td><Spark values={s.weekly.map((w) => w.netStudySeconds)} /></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          <p className={cx(styles.small, styles.muted)}>목표 대비 = 순공시간 ÷ 계획에 적은 예상 시간. 과목은 학습 세션에 지정한 과목이에요(웹캠으로 과목을 추론하지 않음).</p>
        </Card>
        <Card title="과목별 개선 사항">
          <Improvements subjects={r.subjects} />
          <EstimateNote>규칙 기반 참고 문구예요. 성적 향상을 보장하지 않아요.</EstimateNote>
        </Card>
      </div>
    </>
  );
}

function Spark({ values }: { values: readonly number[] }) {
  const max = Math.max(1, ...values);
  return (
    <svg width={Math.max(40, values.length * 14)} height="24" role="img" aria-label="주별 순공시간">
      {values.map((v, i) => <rect key={i} x={i * 14} y={24 - (v / max) * 22} width="10" height={(v / max) * 22} rx="2" fill="#b9aaf5" />)}
    </svg>
  );
}

function Improvements({ subjects }: { subjects: readonly SubjectMonthView[] }) {
  const tips: { key: string; text: string }[] = [];
  for (const s of subjects) {
    const name = s.name ?? "과목 미지정";
    if (s.targetRatio !== null && s.targetRatio < 0.8) tips.push({ key: `${name}-low`, text: `${name}: 계획한 시간의 ${formatPercent(s.targetRatio)}만 공부했어요. 계획량을 줄이거나 시간을 더 확보해 보세요.` });
    if (s.targetRatio !== null && s.targetRatio > 1.3) tips.push({ key: `${name}-high`, text: `${name}: 예상보다 ${formatPercent(s.targetRatio - 1)} 더 걸렸어요. 다음 계획에서는 예상 시간을 늘려 보세요.` });
    if (s.focusRate !== null && s.focusRate < 0.6) tips.push({ key: `${name}-focus`, text: `${name}: 몰입률(AI 추정)이 ${formatPercent(s.focusRate)}예요. 집중이 잘 되는 시간대로 옮겨 보세요.` });
    const w = s.weekly.map((x) => x.netStudySeconds);
    if (w.length >= 2 && w[w.length - 1] === 0 && w.slice(0, -1).some((v) => v > 0)) tips.push({ key: `${name}-gap`, text: `${name}: 이번 주에는 아직 공부하지 않았어요.` });
  }
  if (tips.length === 0) return <Placeholder>지금은 눈에 띄는 개선 사항이 없어요.</Placeholder>;
  return <ul style={{ margin: 0, paddingLeft: 18, display: "grid", gap: 8 }}>{tips.slice(0, 6).map((t) => <li key={t.key}>{t.text}</li>)}</ul>;
}
