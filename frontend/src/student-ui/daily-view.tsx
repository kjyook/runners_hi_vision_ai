
import type { DailyReport, ReflectionView } from "@runners-high/contracts";
import { useEffect, useState } from "react";
import {
  addDays, addMonths, FOCUS_GROUP_TEXT, focusGroupOf, formatClock, formatDateLabel, formatDuration, formatHm, formatPercent,
  monthOf, STATE_TEXT,
} from "./view";
import styles from "./nav.module.css";
import { useStudent } from "./shell";
import { BarChart, Card, cx, EstimateNote, GroupLegend, LoadView, Placeholder, ReportTabs, useLoad } from "./ui";

/** 일간 레포트(SPEC-017 WI-07) */
export function DailyView() {
  const { api, today } = useStudent();
  const [date, setDate] = useState(today);
  const [load, reload] = useLoad(() => api.daily(date), [api, date], date === today ? 60_000 : undefined);
  return (
    <>
      <ReportTabs active="daily">
        <div className={styles.dateNav}>
          <button type="button" className={styles.iconBtn} aria-label="전날" onClick={() => setDate(addDays(date, -1))}>‹</button>
          <strong>{formatDateLabel(date)}</strong>
          <button type="button" className={styles.iconBtn} aria-label="다음날" disabled={date >= today} onClick={() => setDate(addDays(date, 1))}>›</button>
        </div>
        {date !== today && <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => setDate(today)}>오늘</button>}
      </ReportTabs>
      <LoadView load={load} onRetry={reload}>
        {(r) => <Daily report={r} onSaved={reload} />}
      </LoadView>
    </>
  );
}

function diffText(now: number, prev: number, unit: "time" | "count"): string {
  const d = now - prev;
  if (unit === "time") return `어제 ${formatDuration(prev)}${d === 0 ? "" : d > 0 ? ` · ${formatDuration(d)} 더` : ` · ${formatDuration(-d)} 덜`}`;
  return `어제 ${prev}회`;
}

function Daily({ report: r, onSaved }: { report: DailyReport; onSaved: () => void }) {
  const satisfaction = r.reflection.satisfaction;
  return (
    <div className={styles.dailyGrid}>
      <Card title="오늘의 학습현황" className={styles["a-status"]}>
        <div className={styles.kpis} style={{ gridTemplateColumns: "repeat(2, minmax(0, 1fr))", flex: 1 }}>
          <div className={styles.kpi}><h3>▣ 계획 지킴</h3><div className={styles.kpiValue}>{r.planCompletion.done} <small>/ {r.planCompletion.total}</small></div><div className={styles.kpiSub}>({formatPercent(r.planCompletion.rate)})</div></div>
          <div className={cx(styles.kpi, styles.kpiWhite)}><h3>◷ 공부시간</h3><div className={styles.kpiValue}>{formatClock(r.studySeconds)}</div><div className={styles.kpiSub}>휴식 {formatDuration(r.breakSeconds)}</div></div>
          <div className={cx(styles.kpi, styles.kpiPurple)}><h3>◎ 순공시간</h3><div className={styles.kpiValue}>{formatClock(r.netStudySeconds)}</div><div className={styles.kpiSub}>({r.studySeconds > 0 ? formatPercent(r.netStudySeconds / r.studySeconds) : "-"})</div></div>
          <div className={cx(styles.kpi, styles.kpiMint)}><h3>☺ 학습 만족도</h3><div className={styles.kpiValue}>{satisfaction ?? "-"} <small>/ 5</small></div><div className={styles.kpiSub}>{satisfaction ? "★".repeat(satisfaction) + "☆".repeat(5 - satisfaction) : "아직 입력 안 함"}</div></div>
        </div>
      </Card>
      <StudyTimeCard report={r} />
      <Card title="오늘의 학습 결과" className={styles["a-result"]}>
        <div className={styles.kpis} style={{ gridTemplateColumns: "repeat(2, minmax(0, 1fr))", flex: 1 }}>
          <div className={cx(styles.kpi, styles.kpiWhite)}><h3>▣ 계획 지킴</h3><div className={styles.kpiValue}>{r.planCompletion.done}개</div><div className={styles.kpiSub}>(지킴 {formatPercent(r.planCompletion.rate)})</div></div>
          <div className={cx(styles.kpi, styles.kpiWhite)}><h3>◷ 총 공부시간</h3><div className={styles.kpiValue}>{formatDuration(r.studySeconds)}</div><div className={styles.kpiSub}>{diffText(r.studySeconds, r.previous.studySeconds, "time")}</div></div>
          <div className={cx(styles.kpi, styles.kpiWhite)}><h3>▲ 최장 연속 몰입</h3><div className={styles.kpiValue}>{formatDuration(r.longestStreakSeconds)}</div><div className={styles.kpiSub}>(어제 {formatDuration(r.previous.longestStreakSeconds)})</div></div>
          <div className={cx(styles.kpi, styles.kpiWhite)}><h3>△ 이석 횟수</h3><div className={styles.kpiValue}>{r.absenceCount}회</div><div className={styles.kpiSub}>({diffText(r.absenceCount, r.previous.absenceCount, "count")})</div></div>
        </div>
        <p className={cx(styles.small, styles.muted)}>몰입률 {formatPercent(r.focus.rate)} · 측정 비율 {formatPercent(r.focus.coverage)} (AI 추정)</p>
      </Card>

      <ForecastCard report={r} />
      <Card title="시간대별 몰입도" className={styles["a-heat"]} extra={!r.detailExpired && <span className={cx(styles.small, styles.muted)}>AI 추정 · 1칸 = 5분 · 몰입률</span>}>
        {!r.detailExpired && <GroupLegend />}
        {r.detailExpired ? <Placeholder>상세 관찰의 30일 보관 기간이 지났어요.</Placeholder>
          : r.focus.determinateFrames + r.focus.undeterminedFrames === 0 ? <Placeholder>카메라로 측정한 기록이 없어요.</Placeholder> : (
          <div className={styles.heat} style={{ flex: 1, alignContent: "space-evenly", marginTop: 10 }}>
            {r.hourly.filter((h) => (h.hour >= 8 && h.hour <= 22) || h.determinateFrames > 0).map((h) => (
              <div key={h.hour} className={styles.heatRow} style={{ gridTemplateColumns: "34px repeat(12, minmax(0, 1fr)) 40px" }}>
                <span>{String(h.hour).padStart(2, "0")}시</span>
                {h.cells.map((c, i) => {
                  const g = focusGroupOf(c.state);
                  return (
                    <span key={i} className={cx(styles.heatCell, styles[`g-${g ?? "EMPTY"}`])}
                      title={`${formatHm(c.start)} ${g ? FOCUS_GROUP_TEXT[g] : "측정 없음"}${c.state && g === "NONFOCUS" ? `(${STATE_TEXT[c.state]})` : ""}`} />
                  );
                })}
                <span className={styles.rate}>{formatPercent(h.focusRate)}</span>
              </div>
            ))}
          </div>
        )}
        {!r.detailExpired && <p className={cx(styles.small, styles.muted)}>몰입률 = 몰입 ÷ 판정 가능 측정(의심·측정 없음 제외). 측정이 부족한 시간은 "-" 예요.</p>}
      </Card>
      <Card title="과목별 학습 현황" className={styles["a-subjects"]}>
        {r.subjects.length === 0 ? <Placeholder>과목별 기록이 없어요.</Placeholder> : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th>과목</th><th className={styles.num}>공부시간</th><th className={styles.num}>몰입률</th></tr></thead>
              <tbody>
                {r.subjects.map((s) => (
                  <tr key={s.subjectId ?? "none"}>
                    <td><span className={cx(styles.badge, styles["b-IN_PROGRESS"])}>{s.name ?? "과목 미지정"}</span></td>
                    <td className={styles.num}>{formatDuration(s.studySeconds)}</td>
                    <td className={styles.num} style={{ color: s.focusRate !== null && s.focusRate >= 0.8 ? "#1f9d6b" : undefined }}>{formatPercent(s.focusRate)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      <Card title="오늘의 루틴" className={styles["a-routine"]} extra={<span className={cx(styles.small, styles.muted)}>{r.routine ? (r.routine.generatedBy === "EDITED" ? "직접 수정" : "자동 생성") : ""}</span>}>
        {!r.routine || r.routine.blocks.length === 0 ? <Placeholder>이 날짜의 루틴이 없어요.</Placeholder> : (
          <ol className={styles.route}>
            {r.routine.blocks.map((b) => (
              <li key={b.blockId} className={styles.routeItem} data-type={b.type} data-status={b.status}>
                <span className={styles.routeTime}>{formatHm(b.startsAt)} - {formatHm(b.endsAt)}</span>
                <span><span className={styles.routeTitle}>{b.type === "BREAK" ? b.label : b.subjectName ?? b.planTitle ?? "복습"}</span><br /><span className={styles.routeSub}>{b.type === "BREAK" ? "휴식" : b.label}</span></span>
                <span className={cx(styles.badge, b.status === "DONE" ? styles["b-DONE"] : b.type === "BREAK" ? styles["b-BREAK"] : b.label?.includes("집중이 가장") ? styles["b-GOLDEN"] : styles["b-PLANNED"])}>
                  {b.status === "DONE" ? "완료" : b.status === "SKIPPED" ? "건너뜀" : b.type === "BREAK" ? "휴식" : b.label?.includes("집중이 가장") ? "골든타임" : "예정"}
                </span>
              </li>
            ))}
          </ol>
        )}
      </Card>
      <ReflectionCard date={r.date} reflection={r.reflection} onSaved={onSaved} />
    </div>
  );
}

type Range = "day" | "week" | "month";

/** 학습 시간 분석: 오늘(시간별)·7일·30일 */
function StudyTimeCard({ report: r }: { report: DailyReport }) {
  const { api } = useStudent();
  const [range, setRange] = useState<Range>("day");
  const [series, setSeries] = useState<{ labels: string[]; study: number[]; net: number[] } | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    let cancelled = false;
    setError(null);
    if (range === "day") {
      const hours = r.hourly.filter((h) => (h.hour >= 8 && h.hour <= 22) || h.studySeconds > 0);
      setSeries({ labels: hours.map((h) => `${String(h.hour).padStart(2, "0")}시`), study: hours.map((h) => h.studySeconds), net: hours.map((h) => h.netStudySeconds) });
      return;
    }
    setSeries(null);
    const load = range === "week"
      ? Promise.all([api.weekly(addDays(r.date, -6)), api.weekly(r.date)]).then(([a, b]) => [...a.days, ...b.days])
      : Promise.all([api.monthly(addMonths(monthOf(r.date), -1)), api.monthly(monthOf(r.date))]).then(([a, b]) => [...a.calendar, ...b.calendar]);
    load.then((rows) => {
      if (cancelled) return;
      const from = addDays(r.date, range === "week" ? -6 : -29);
      const picked = rows.filter((d) => d.date >= from && d.date <= r.date);
      setSeries({ labels: picked.map((d) => `${Number(d.date.slice(5, 7))}/${Number(d.date.slice(8))}`), study: picked.map((d) => d.studySeconds), net: picked.map((d) => d.netStudySeconds) });
    }).catch((e: unknown) => { if (!cancelled) setError(e instanceof Error ? e.message : "불러오지 못했습니다."); });
    return () => { cancelled = true; };
  }, [api, r, range]);

  return (
    <Card title="학습 시간 분석" className={styles["a-time"]} extra={
      <div className={styles.seg} role="group" aria-label="기간">
        {(["day", "week", "month"] as const).map((k) => (
          <button key={k} type="button" className={range === k ? styles.segActive : undefined} aria-pressed={range === k} onClick={() => setRange(k)}>
            {k === "day" ? "오늘" : k === "week" ? "7일" : "30일"}
          </button>
        ))}
      </div>}>
      <div className={styles.legend}><span><i style={{ background: "#93b4fb" }} />공부시간</span><span><i style={{ background: "#b9aaf5" }} />순공시간</span></div>
      <div className={styles.cardFill}>
        {error ? <Placeholder error>{error}</Placeholder> : !series ? <Placeholder>불러오는 중…</Placeholder>
          : series.study.every((v) => v === 0) ? <Placeholder>이 기간의 학습 기록이 없어요.</Placeholder> : (
            <BarChart labels={series.labels} series={[
              { key: "study", label: "공부시간", color: "#93b4fb", values: series.study },
              { key: "net", label: "순공시간", color: "#b9aaf5", values: series.net },
            ]} />
          )}
      </div>
    </Card>
  );
}

function ForecastCard({ report: r }: { report: DailyReport }) {
  const f = r.forecast;
  const { today } = useStudent();
  const day = f.date === addDays(today, 1) ? "내일" : `${formatDateLabel(f.date).slice(-2, -1)}요일`;
  return (
    <Card title="몰입도 예보" className={styles["a-forecast"]} extra={<span className={cx(styles.badge, styles["b-ESTIMATE"])}>과거 경향</span>}>
      {!f.best ? (
        <Placeholder>같은 시간대 기록이 3일 이상 쌓이면 보여 드려요.</Placeholder>
      ) : (
        <div className={styles.grid2} style={{ gap: 10 }}>
          <div className={cx(styles.kpi, styles.kpiMint)}>
            <h3>{day} {f.best.hour}시</h3>
            <div className={styles.kpiValue}>{formatPercent(f.best.value)}</div>
            <div className={styles.kpiSub}><span className={cx(styles.badge, styles["b-GOOD"])}>좋음</span> {f.best.observedDays}일 관측</div>
          </div>
          {f.worst && f.worst.hour !== f.best.hour && (
            <div className={cx(styles.kpi, styles.kpiPink)}>
              <h3>{day} {f.worst.hour}시</h3>
              <div className={styles.kpiValue}>{formatPercent(f.worst.value)}</div>
              <div className={styles.kpiSub}><span className={cx(styles.badge, styles["b-WARN"])}>주의</span> {f.worst.observedDays}일 관측</div>
            </div>
          )}
        </div>
      )}
      <EstimateNote>{f.basis}의 시간대별 몰입률이에요. 예측 확률이 아니며 컨디션·과목에 따라 달라져요.</EstimateNote>
    </Card>
  );
}

function ReflectionCard({ date, reflection, onSaved }: { date: string; reflection: ReflectionView; onSaved: () => void }) {
  const { api } = useStudent();
  const [score, setScore] = useState<number | null>(reflection.satisfaction);
  const [memo, setMemo] = useState(reflection.memo ?? "");
  const [msg, setMsg] = useState<string | null>(null);
  useEffect(() => { setScore(reflection.satisfaction); setMemo(reflection.memo ?? ""); }, [reflection.satisfaction, reflection.memo, date]);
  async function save() {
    setMsg(null);
    try {
      await api.saveReflection(date, { satisfaction: score, memo });
      setMsg("저장했어요.");
      onSaved();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : "저장하지 못했습니다.");
    }
  }
  return (
    <Card title="학습 만족도 & 평가 메모" className={styles["a-memo"]} extra={<button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void save()}>저장</button>}>
      <div className={styles.row} role="radiogroup" aria-label="학습 만족도">
        {[1, 2, 3, 4, 5].map((v) => (
          <button key={v} type="button" role="radio" aria-checked={score === v} aria-label={`${v}점`}
            className={styles.iconBtn} style={{ fontSize: 24, color: score !== null && v <= score ? "#f0b429" : "#c9ccd8" }}
            onClick={() => setScore(score === v ? null : v)}>★</button>
        ))}
        <strong>{score ?? "-"} / 5</strong>
      </div>
      <textarea className={styles.textarea} maxLength={1000} value={memo} onChange={(e) => setMemo(e.target.value)} placeholder="오늘 공부는 어땠나요? 내일은 무엇을 바꿔 볼까요?" aria-label="평가 메모" />
      {msg && <p className={cx(styles.small, styles.muted)} role="status">{msg}</p>}
      <p className={cx(styles.small, styles.muted)}>메모는 나만 볼 수 있어요(감독관에게 보이지 않음).</p>
    </Card>
  );
}
