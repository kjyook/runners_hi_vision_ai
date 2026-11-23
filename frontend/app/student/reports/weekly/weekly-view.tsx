"use client";

import type { WeeklyReport } from "@runners-high/contracts";
import { useState } from "react";
import {
  addDays, clamp01, formatDeltaPoints, formatDuration, formatPercent, mondayOf, WEEKDAY_TEXT,
} from "../../../../lib/student-nav/view";
import styles from "../../nav.module.css";
import { useStudent } from "../../student-shell";
import { BarChart, Card, cx, EstimateNote, Gauge, heatColor, LoadView, Placeholder, ReportTabs, Ring, useLoad } from "../../ui";

/** 주간 레포트(SPEC-016 WI-08) */
export function WeeklyView() {
  const { api, today } = useStudent();
  const thisWeek = mondayOf(today);
  const [week, setWeek] = useState(thisWeek);
  const [load, reload] = useLoad(() => api.weekly(week), [api, week]);
  return (
    <>
      <ReportTabs active="weekly">
        <div className={styles.dateNav}>
          <button type="button" className={styles.iconBtn} aria-label="지난주" onClick={() => setWeek(addDays(week, -7))}>‹</button>
          <strong>{week.replaceAll("-", ". ")} ~ {addDays(week, 6).replaceAll("-", ". ")}</strong>
          <button type="button" className={styles.iconBtn} aria-label="다음 주" disabled={week >= thisWeek} onClick={() => setWeek(addDays(week, 7))}>›</button>
        </div>
        {week !== thisWeek && <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => setWeek(thisWeek)}>이번 주</button>}
      </ReportTabs>
      <LoadView load={load} onRetry={reload}>{(r) => <Weekly report={r} />}</LoadView>
    </>
  );
}

function deltaClass(d: number | null): string | undefined {
  if (d === null) return undefined;
  return d >= 0 ? styles["b-GOOD"] : styles["b-WARN"];
}

function Weekly({ report: r }: { report: WeeklyReport }) {
  const [tab, setTab] = useState<"hour" | "day">("hour");
  const pc = r.planCompletion;
  return (
    <div className={styles.weeklyGrid}>
        <Card title="지난주 대비 순공률" className={styles["a-ratio"]} extra={r.netStudyRatioDelta !== null ? <span className={cx(styles.badge, deltaClass(r.netStudyRatioDelta))}>{formatDeltaPoints(r.netStudyRatioDelta)}</span> : undefined}>
          {r.studySeconds === 0 ? <Placeholder>이번 주 학습 기록이 없어요.</Placeholder> : (
            <>
              <Gauge value={r.netStudyRatio} label="순공률" />
              <p className={cx(styles.small, styles.muted)} style={{ textAlign: "center", marginTop: 0 }}>
                순공 {formatDuration(r.netStudySeconds)} / 공부 {formatDuration(r.studySeconds)} · 지난주 {formatPercent(r.previousNetStudyRatio)}
              </p>
              <BarChart height={130} labels={r.days.map((_, i) => WEEKDAY_TEXT[i] ?? "")}
                series={[{ key: "net", label: "순공시간", color: "#1fae8c", values: r.days.map((d) => d.netStudySeconds) }]} />
            </>
          )}
        </Card>
          <Card title="학습 계획 달성률" className={styles["a-plan"]}>
            {pc.total === 0 ? <Placeholder>이번 주 계획이 없어요.</Placeholder> : (
              <div className={styles.ringWrap}>
                <Ring value={pc.rate} label="달성" size={130} />
                <div className={styles.facts}>
                  <div className={styles.legend} style={{ flexDirection: "column", gap: 8, fontSize: 13 }}>
                    <span><i className={styles["c-FOCUSED"]} />완료 <b>{pc.done} / {pc.total}</b></span>
                    <span><i className={styles["c-BREAK"]} />진행 중 <b>{pc.inProgress} / {pc.total}</b></span>
                    <span><i className={styles["c-MISSING"]} />미달성 <b>{pc.missed} / {pc.total}</b></span>
                  </div>
                </div>
              </div>
            )}
          </Card>
          <Card title="자습 비율" className={styles["a-self"]} extra={r.selfStudyRatioDelta !== null ? <span className={cx(styles.badge, deltaClass(r.selfStudyRatioDelta))}>{formatDeltaPoints(r.selfStudyRatioDelta)}</span> : undefined}>
            <div className={styles.kpiValue}>{formatPercent(r.selfStudyRatio)}</div>
            <div className={styles.bar} style={{ marginTop: 10 }}><span style={{ width: `${clamp01(r.selfStudyRatio) * 100}%` }} /></div>
            <p className={cx(styles.small, styles.muted)}>자습 ÷ (자습 + 수업) 세션 시간</p>
          </Card>
        <Card title="시간대·요일별 집중 패턴" className={styles["a-heat"]} extra={
          <div className={styles.seg} role="group" aria-label="보기">
            <button type="button" className={tab === "hour" ? styles.segActive : undefined} onClick={() => setTab("hour")}>시간대</button>
            <button type="button" className={tab === "day" ? styles.segActive : undefined} onClick={() => setTab("day")}>요일</button>
          </div>}>
          {tab === "hour" ? <Heatmap report={r} /> : (
            <BarChart unit="%" height={200} labels={r.days.map((_, i) => WEEKDAY_TEXT[i] ?? "")}
              series={[{ key: "rate", label: "몰입률", color: "#1fae8c", values: r.days.map((d) => d.focusRate) }]} />
          )}
          <p className={cx(styles.small, styles.muted)}>AI 추정 몰입률. 측정이 5분 미만인 칸은 빗금(미측정)이에요.</p>
        </Card>
        <Card title="학습 습관 개선" className={styles["a-habit"]}>
          <div className={styles.habitGrid}>
            {r.habits.map((h) => (
              <div key={h.rule} className={styles.habit}>
                <strong>{h.rule === "GOLDEN_TIME" ? "골든타임 활용하기" : h.rule === "EVENING_DROP" ? "저녁 시간대 휴식" : h.rule === "STREAK" ? "지속 시간 늘리기" : "기록 모으기"}</strong>
                <span>{h.message}</span>
                <span className={cx(styles.small, styles.muted)}>{h.evidence}</span>
              </div>
            ))}
          </div>
          <EstimateNote>규칙 기반 참고 제안이에요. 직접 판단해서 골라 써요.</EstimateNote>
        </Card>
        <Card title="이번 주 학습 패턴" className={styles["a-pattern"]}>
          {r.studySeconds === 0 ? <Placeholder>기록이 없어요.</Placeholder> : (
            <BarChart labels={r.days.map((_, i) => WEEKDAY_TEXT[i] ?? "")}
              series={[
                { key: "net", label: "순공시간", color: "#7c6cf0", values: r.days.map((d) => d.netStudySeconds) },
                { key: "study", label: "공부시간", color: "#d9dcee", values: r.days.map((d) => d.studySeconds) },
              ]}
              line={{ label: "몰입률", color: "#1fae8c", values: r.days.map((d) => d.focusRate) }} />
          )}
          <div className={styles.legend}><span><i style={{ background: "#7c6cf0" }} />순공시간</span><span><i style={{ background: "#d9dcee" }} />공부시간</span><span><i style={{ background: "#1fae8c" }} />몰입률(AI)</span></div>
          <p className={cx(styles.small, styles.muted)}>이번 주 {formatDuration(r.studySeconds)} · 지난주 {formatDuration(r.previousStudySeconds)}</p>
        </Card>
    </div>
  );
}

function Heatmap({ report: r }: { report: WeeklyReport }) {
  if (r.heatmap.every((c) => c.determinateFrames === 0)) return <Placeholder>카메라로 측정한 기록이 없어요.</Placeholder>;
  return (
    <div className={styles.heat}>
      <div className={styles.heatRow} style={{ gridTemplateColumns: "44px repeat(7, minmax(0, 1fr))" }}>
        <span />{WEEKDAY_TEXT.map((d) => <span key={d} style={{ textAlign: "center" }}>{d}</span>)}
      </div>
      {r.heatmapHours.map((h) => (
        <div key={h} className={styles.heatRow} style={{ gridTemplateColumns: "44px repeat(7, minmax(0, 1fr))" }}>
          <span>{String(h).padStart(2, "0")}-{String(h + 2).padStart(2, "0")}</span>
          {[0, 1, 2, 3, 4, 5, 6].map((d) => {
            const c = r.heatmap.find((x) => x.dayIndex === d && x.hour === h);
            const rate = c?.focusRate ?? null;
            return (
              <span key={d} className={cx(styles.heatCell, styles.heatBig, rate === null && styles["c-EMPTY"])} style={{ background: heatColor(rate) }}
                title={`${WEEKDAY_TEXT[d]} ${h}~${h + 2}시 ${rate === null ? "미측정" : formatPercent(rate)}`} />
            );
          })}
        </div>
      ))}
      <div className={styles.legend}><span><i style={{ background: heatColor(0.1) }} />낮음</span><span><i style={{ background: heatColor(0.9) }} />높음</span><span><i className={styles["c-EMPTY"]} />미측정</span></div>
    </div>
  );
}
