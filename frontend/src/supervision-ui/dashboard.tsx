
import type { SupervisionOverview as ClassroomOverview, SupervisionStudentRow as ClassroomStudentRow, SupervisionStudentReport as StudentReport, SupervisionTrendPoint as TrendPoint } from "@runners-high/contracts";
import { useRouter } from "../ui/router";
import { useEffect, useMemo, useState } from "react";
import { filterRows, formatHm, formatMinutes, formatPercent, labelOf, LABEL_TEXT, TIMELINE_TEXT, FILTER_LABELS, type FilterKey } from "./view";
import { StudentCard } from "./student-card";
import { useLiveStudentPhoto } from "./live-photo";
import { NoClassroom, useSupervision as useSupervisor } from "./shell";
import styles from "./supervisor.module.css";
import { cx, LabelBadge, Placeholder } from "./ui";

type Tab = "status" | "report";

/** 감독관 대시보드(SPEC-015 디자인, SPEC-018 데이터): 요약 4종 · 학생 현황/리포트 탭 · 오른쪽 카드(시간대별 몰입도 ↔ 학생 상세) */
export function Dashboard() {
  const { overview, overviewError, classroomId, facilityId, role, setFocusStudentId } = useSupervisor();
  const router = useRouter();
  const [tab, setTab] = useState<Tab>("status");
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [reportFocusId, setReportFocusId] = useState<string | null>(null);

  // 반 변경 → 학생 선택 초기화(오른쪽 카드는 학급 그래프로)
  useEffect(() => {
    setSelectedId(null);
    setReportFocusId(null);
  }, [classroomId]);

  const selected = overview?.students.find((s) => s.studentId === selectedId);
  const enabled = tab === "status" && role === "facility_admin" && selected?.sessionState === "active";
  const photo = useLiveStudentPhoto(enabled ? facilityId : null, enabled ? selected.studentId : null);
  if (classroomId === null) return <NoClassroom />;
  if (!overview) return <Placeholder error={Boolean(overviewError)}>{overviewError ?? "반 현황을 불러오는 중…"}</Placeholder>;

  return (
    <>
      <SummaryCards overview={overview} />
      <div className={styles.dashGrid}>
        <section className={styles.card}>
          <div className={styles.tabs} role="tablist" aria-label="학생 보기">
            <button type="button" role="tab" aria-selected={tab === "status"} className={cx(styles.tab, tab === "status" && styles.tabActive)} onClick={() => setTab("status")}>실시간 학생 현황</button>
            <button type="button" role="tab" aria-selected={tab === "report"} className={cx(styles.tab, tab === "report" && styles.tabActive)} onClick={() => setTab("report")}>학생 리포트</button>
          </div>
          {tab === "status"
            ? <StatusTable rows={overview.students} selectedId={selectedId} onSelect={setSelectedId} />
            : <ReportList rows={overview.students} focusId={reportFocusId} />}
        </section>
        {selected ? (
          <StudentCard
            key={selected.studentId}
            row={selected}
            photo={enabled ? photo : undefined}
            onClose={() => setSelectedId(null)}
            onReport={() => { setReportFocusId(selected.studentId); setTab("report"); }}
            onAlerts={() => { setFocusStudentId(selected.studentId); router.push("/supervisor/alerts"); }}
          />
        ) : (
          <TrendCard points={overview.hourlyTrend} classroomName={overview.classroom.displayName} />
        )}
      </div>
    </>
  );
}

function SummaryCards({ overview }: { overview: ClassroomOverview }) {
  const { summary, comparison, classroom } = overview;
  const max = Math.max(1, ...comparison.map((c) => c.focusRate10m ?? 0));
  return (
    <div className={styles.summary}>
      <div className={cx(styles.stat, styles.statBlue)}>
        <h3>학습 중 학생</h3>
        <div className={styles.statValue}>{summary.studyingStudents} <small>/ {summary.totalStudents}</small></div>
      </div>
      <div className={cx(styles.stat, styles.statCompare)}>
        <h3>반별 몰입 관찰 비율(AI 추정) <span className={cx(styles.muted, styles.small)}>최근 10분</span></h3>
        <div className={styles.bars}>
          {comparison.map((c) => (
            <div key={c.classroomId} className={cx(styles.barRow, c.classroomId === classroom.classroomId && styles.barRowActive)}>
              <span>{c.displayName}</span>
              <span className={styles.barTrack}><span className={styles.barFill} style={{ width: `${((c.focusRate10m ?? 0) / max) * 100}%` }} /></span>
              <span className={styles.barValue}>{formatPercent(c.focusRate10m)}</span>
            </div>
          ))}
        </div>
        {summary.focusRate10m === null && <p className={cx(styles.muted, styles.small)} style={{ margin: "6px 0 0" }}>데이터 부족: 최근 10분 측정이 충분하지 않은 반은 "-" 로 표시합니다.</p>}
      </div>
      <div className={cx(styles.stat, styles.statPink)}>
        <h3>주의 학생</h3>
        <div className={styles.statValue}>{summary.attentionCount}</div>
      </div>
      <div className={cx(styles.stat, styles.statMint)}>
        <h3>평균 연속 몰입시간</h3>
        <div className={styles.statValue}>{summary.avgCurrentStreakSeconds === null ? "-" : formatMinutes(summary.avgCurrentStreakSeconds)}</div>
      </div>
    </div>
  );
}

function StatusTable({ rows, selectedId, onSelect }: { rows: readonly ClassroomStudentRow[]; selectedId: string | null; onSelect: (id: string) => void }) {
  const [filter, setFilter] = useState<FilterKey | "ATTENTION">("ALL");
  const shown = filter === "ATTENTION" ? rows.filter((r) => r.attention) : filterRows(rows, filter, "");
  return (
    <>
      <div className={styles.cardHead}>
        <h2>실시간 학생 현황</h2>
        <span style={{ flex: 1 }} />
        <select className={styles.select} aria-label="상태 필터" value={filter} onChange={(e) => setFilter(e.target.value as FilterKey | "ATTENTION")}>
          <option value="ALL">전체 상태</option>
          <option value="ATTENTION">주의 학생</option>
          {FILTER_LABELS.map((l) => <option key={l} value={l}>{LABEL_TEXT[l]}</option>)}
        </select>
      </div>
      {shown.length === 0 ? <Placeholder>해당하는 학생이 없습니다.</Placeholder> : (
        <div className={styles.tableWrap}>
          <table className={styles.table}>
            <thead><tr><th>학생명</th><th>상태</th><th>최근 10분 몰입 관찰 비율</th><th>마지막 보고</th><th aria-label="상세" /></tr></thead>
            <tbody>
              {shown.map((r) => (
                <tr key={r.studentId}
                  className={cx(styles.rowBtn, r.studentId === selectedId && styles.rowSelected, r.attention && styles.rowAttention)}
                  onClick={() => onSelect(r.studentId)}
                  onKeyDown={(e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); onSelect(r.studentId); } }}
                  tabIndex={0} aria-selected={r.studentId === selectedId}>
                  <td>{r.displayName}{r.attention && <span className={styles.small} style={{ color: "var(--danger)", marginLeft: 6 }}>주의</span>}</td>
                  <td><LabelBadge label={labelOf(r)} /></td>
                  <td>{formatPercent(r.focusRate10m)}</td>
                  <td>{formatHm(r.lastReportAt)}</td>
                  <td className={styles.chev} aria-hidden="true">›</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </>
  );
}

const TIMELINE_KEYS = ["FOCUSED", "LYING_DOWN", "PHONE_USAGE", "ABSENCE", "UNDETERMINED"] as const;

function ReportList({ rows, focusId }: { rows: readonly ClassroomStudentRow[]; focusId: string | null }) {
  const { api } = useSupervisor();
  const [reports, setReports] = useState<Map<string, StudentReport>>(new Map());
  const [loading, setLoading] = useState(true);
  const idsKey = useMemo(() => rows.map((r) => r.studentId).join(","), [rows]);

  useEffect(() => {
    let cancelled = false;
    const ids = idsKey ? idsKey.split(",") : [];
    async function load() {
      const next = new Map<string, StudentReport>();
      for (let i = 0; i < ids.length; i += 6) { // 동시에 6개까지
        const chunk = await Promise.all(ids.slice(i, i + 6).map((id) => api.report(id, 60).catch(() => null)));
        chunk.forEach((r) => { if (r) next.set(r.studentId, r); });
      }
      if (!cancelled) { setReports(next); setLoading(false); }
    }
    void load();
    const timer = setInterval(() => void load(), 60_000);
    return () => { cancelled = true; clearInterval(timer); };
  }, [api, idsKey]);

  useEffect(() => {
    if (focusId === null) return;
    document.getElementById(`report-${focusId}`)?.scrollIntoView({ block: "center" });
  }, [focusId, loading]);

  return (
    <>
      <div className={styles.cardHead}>
        <h2>학생 리포트</h2>
        <span className={cx(styles.muted, styles.small)}>최근 1시간 · 1칸 = 1분</span>
      </div>
      <div className={styles.legend} aria-label="타임라인 범례">
        {TIMELINE_KEYS.map((k) => <span key={k}><i className={styles[`c-${k}`]} />{TIMELINE_TEXT[k]}</span>)}
        <span><i className={styles["c-EMPTY"]} />측정 없음</span>
      </div>
      {loading ? <Placeholder>리포트를 불러오는 중…</Placeholder> : (
        <div className={styles.tableWrap}>
          {rows.map((row) => {
            const r = reports.get(row.studentId);
            return (
              <div key={row.studentId} id={`report-${row.studentId}`} className={cx(row.studentId === focusId && styles.reportFocus)}>
                <div className={styles.reportRow}>
                  <strong>{row.displayName}</strong>
                  <span className={styles.metric}>1시간 몰입 관찰 비율<b>{formatPercent(r?.focusRate)}</b></span>
                  <span className={styles.metric}>몰입시간<b>{r ? formatMinutes(r.focusedSeconds) : "-"}</b></span>
                  <span className={styles.metric}>최장 연속<b>{r ? formatMinutes(r.longestStreakSeconds) : "-"}</b></span>
                  <span className={styles.metric}>이탈<b>{r ? `${r.absenceCount}회` : "-"}</b></span>
                </div>
                <div className={styles.timeline} role="img" aria-label={`${row.displayName} 최근 1시간 학습 상태`}>
                  {(r?.timeline ?? Array.from({ length: 60 }, () => null)).map((c, i) => (
                    <span key={i} className={cx(styles.cell, styles[`c-${c?.state ?? "EMPTY"}`])}
                      title={c ? `${formatHm(c.start)} ${c.state ? TIMELINE_TEXT[c.state] : "측정 없음"}` : undefined} />
                  ))}
                </div>
              </div>
            );
          })}
        </div>
      )}
    </>
  );
}

/** 시간대별 학급 평균 몰입률(꺾은선). 데이터 부족 구간은 점을 찍지 않고 선을 끊는다 */
function TrendCard({ points, classroomName }: { points: readonly TrendPoint[]; classroomName: string }) {
  const [hover, setHover] = useState<number | null>(null);
  const W = 520, H = 260, L = 44, R = 16, T = 20, B = 36;
  const n = points.length;
  const x = (i: number) => L + (n <= 1 ? 0 : (i * (W - L - R)) / (n - 1));
  const y = (rate: number) => T + (1 - rate) * (H - T - B);
  const segments: string[] = [];
  let current = "";
  points.forEach((p, i) => {
    if (p.focusRate === null) { if (current) segments.push(current); current = ""; return; }
    current += `${current ? "L" : "M"}${x(i)} ${y(p.focusRate)}`;
  });
  if (current) segments.push(current);
  const hasData = points.some((p) => p.focusRate !== null);
  const hp = hover === null ? null : points[hover];

  return (
    <section className={styles.card} aria-labelledby="trend-title">
      <div className={styles.cardHead}>
        <h2 id="trend-title">시간대별 반 몰입 관찰 비율 <span className={cx(styles.muted, styles.small)}>오늘 · {classroomName}</span></h2>
      </div>
      {!hasData && <p className={cx(styles.muted, styles.small)}>오늘 측정 데이터가 부족합니다.</p>}
      <svg className={styles.chart} viewBox={`0 0 ${W} ${H}`} role="img" aria-label="시간대별 학급 평균 몰입률">
        {[0, 0.2, 0.4, 0.6, 0.8, 1].map((t) => (
          <g key={t}>
            <line x1={L} x2={W - R} y1={y(t)} y2={y(t)} stroke="#eceef5" />
            <text x={L - 8} y={y(t) + 4} textAnchor="end" fontSize="11" fill="#6b7088">{Math.round(t * 100)}%</text>
          </g>
        ))}
        {points.map((p, i) => (
          <text key={p.hour} x={x(i)} y={H - 12} textAnchor="middle" fontSize="11" fill={hover === i ? "#5b4fe0" : "#6b7088"}>
            {String(p.hour).padStart(2, "0")}시
          </text>
        ))}
        {segments.map((d, i) => <path key={i} d={`${d}`} fill="none" stroke="#5b4fe0" strokeWidth="2.5" strokeLinejoin="round" />)}
        {points.map((p, i) => p.focusRate === null ? null : (
          <circle key={p.hour} cx={x(i)} cy={y(p.focusRate)} r={hover === i ? 6 : 4} fill={hover === i ? "#5b4fe0" : "#fff"} stroke="#5b4fe0" strokeWidth="2" />
        ))}
        {hp && hp.focusRate !== null && hover !== null && (
          <g>
            <line x1={x(hover)} x2={x(hover)} y1={T} y2={H - B} stroke="#5b4fe0" strokeDasharray="4 4" />
            <rect x={Math.min(Math.max(x(hover) - 58, L), W - R - 116)} y={2} width={116} height={24} rx={8} fill="#fff" stroke="#5b4fe0" />
            <text x={Math.min(Math.max(x(hover), L + 58), W - R - 58)} y={19} textAnchor="middle" fontSize="12" fontWeight="700" fill="#5b4fe0">
              {String(hp.hour).padStart(2, "0")}–{String(hp.hour + 2).padStart(2, "0")}시 {formatPercent(hp.focusRate)}
            </text>
          </g>
        )}
        {points.map((p, i) => (
          <rect key={`hit-${p.hour}`} x={x(i) - (W - L - R) / (2 * Math.max(1, n - 1))} y={T} width={(W - L - R) / Math.max(1, n - 1)} height={H - T - B}
            fill="transparent" onMouseEnter={() => setHover(i)} onMouseLeave={() => setHover(null)}>
            <title>{`${String(p.hour).padStart(2, "0")}–${String(p.hour + 2).padStart(2, "0")}시 ${p.focusRate === null ? "데이터 부족" : formatPercent(p.focusRate)}`}</title>
          </rect>
        ))}
      </svg>
      <p className={cx(styles.muted, styles.small)}>학생을 누르면 이 자리에 학생 상세 정보가 나타납니다.</p>
    </section>
  );
}
