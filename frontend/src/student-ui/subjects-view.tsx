import type {
  AchievementScale, CatalogSubjectView, SubjectCandidate, SubjectGuidanceView, SubjectPathView, SubjectRecommendationView, SubjectSelfReport,
} from "@runners-high/contracts";
import { useEffect, useMemo, useState } from "react";
import styles from "./nav.module.css";
import { useStudent } from "./shell";
import { Card, cx, EstimateNote, LoadView, Placeholder, useLoad } from "./ui";
import { formatDateLabel, formatDuration, formatHm, formatPercent, monthOf, todayKst } from "./view";

// 고교 선택과목 추천(SPEC-017 WI-10, SPEC-018-WI-07). 진로 연계·흥미(자기보고)·성취·학습 몰입(보조)을 따로 보여 주고
// 있는 지표만 가중 평균한 "적합 점수(참고)"로 상위 3개와 과목 조합 경로를 보여 준다. 확률·합격 가능성처럼 표현하지 않는다.

const METRICS = [
  { key: "career", label: "진로 연계", color: "#5b4fe0" },
  { key: "interest", label: "흥미(자기보고)", color: "#1fae8c" },
  { key: "achievement", label: "성취", color: "#3e7bfa" },
  { key: "engagement", label: "학습 몰입(보조)", color: "#f08c3a" },
] as const;
type MetricKey = (typeof METRICS)[number]["key"];
const LEVEL_TEXT = { CORE: "핵심", RECOMMENDED: "권장", RELATED: "관련" } as const;

interface Draft { interest: string; scale: "" | AchievementScale; value: string; completed: boolean }
const emptyDraft: Draft = { interest: "", scale: "", value: "", completed: false };

export function SubjectsView() {
  const { api } = useStudent();
  const [load, reload] = useLoad(() => api.subjectGuidance(), [api]);
  return <LoadView load={load} onRetry={reload}>{(g) => <Guidance initial={g} />}</LoadView>;
}

function Guidance({ initial }: { initial: SubjectGuidanceView }) {
  const [g, setG] = useState(initial);
  const [rec, setRec] = useState<SubjectRecommendationView | null>(initial.latest);
  useEffect(() => { setG(initial); setRec(initial.latest); }, [initial]);
  const names = useMemo(() => Object.fromEntries(g.subjects.map((s) => [s.code, s.name])), [g.subjects]);
  return (
    <div className={styles.stack}>
      <EstimateNote>
        선택과목 추천은 지금의 학습 데이터와 희망 진로로 만든 참고 지표예요. 과목 선택을 강제하지 않으며, 최종 선택은 학생·보호자·학교가 함께 정해요.
        {g.example ? ` ${g.notice}` : ""}
      </EstimateNote>
      <div className={styles.grid3}>
        <CareerCard g={g} onSaved={setG} />
        <RecommendCard g={g} rec={rec} onRecommended={setRec} className={styles.span2} />
      </div>
      {rec && rec.result.status === "ok" && <Results rec={rec} names={names} />}
      <SelfReportCard g={g} onSaved={setG} />
      <BehaviorCard />
    </div>
  );
}

function CareerCard({ g, onSaved }: { g: SubjectGuidanceView; onSaved: (g: SubjectGuidanceView) => void }) {
  const { api } = useStudent();
  const [picked, setPicked] = useState<string[]>([...g.careers]);
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const dirty = picked.join() !== g.careers.join();
  function toggle(code: string) {
    setMsg(null);
    setPicked((p) => (p.includes(code) ? p.filter((x) => x !== code) : p.length >= 3 ? p : [...p, code]));
  }
  async function save() {
    setBusy(true);
    try { onSaved(await api.saveCareers(picked)); setMsg("저장했어요."); }
    catch (e) { setMsg(e instanceof Error ? e.message : "저장하지 못했어요."); }
    finally { setBusy(false); }
  }
  return (
    <Card title="희망 진로" extra={<span className={cx(styles.small, styles.muted)}>최대 3개 · 고른 순서가 우선순위</span>}>
      <div className={styles.facts}>
        <div className={styles.chips} role="group" aria-label="희망 진로">
          {g.careerOptions.map((c) => {
            const i = picked.indexOf(c.code);
            return (
              <button key={c.code} type="button" className={cx(styles.chip, i >= 0 && styles.chipActive)} aria-pressed={i >= 0} onClick={() => toggle(c.code)}>
                {i >= 0 ? `${i + 1}. ` : ""}{c.name}
              </button>
            );
          })}
        </div>
        {picked.length >= 3 && <p className={cx(styles.small, styles.muted)} style={{ margin: 0 }}>3개까지 고를 수 있어요. 바꾸려면 하나를 먼저 빼 주세요.</p>}
        <button type="button" className={cx(styles.btn, styles.btnPrimary)} disabled={busy || !dirty} onClick={() => void save()}>진로 저장</button>
        {msg && <p className={cx(styles.small, styles.muted)} role="status" style={{ margin: 0 }}>{msg}</p>}
      </div>
    </Card>
  );
}

function RecommendCard({ g, rec, onRecommended, className }: {
  g: SubjectGuidanceView; rec: SubjectRecommendationView | null; onRecommended: (r: SubjectRecommendationView) => void; className?: string;
}) {
  const { api } = useStudent();
  const [grade, setGrade] = useState<number>(rec?.input.grade ?? 2);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  async function run() {
    setBusy(true);
    setError(null);
    try { onRecommended(await api.recommendSubjects(grade)); }
    catch (e) { setError(e instanceof Error ? e.message : "추천을 만들지 못했어요."); }
    finally { setBusy(false); }
  }
  const weights = METRICS.map((m) => `${m.label} ${Math.round((g.weights[m.key] ?? 0) * 100)}%`).join(" · ");
  return (
    <Card title="추천 받기" className={className}
      extra={g.example ? <span className={cx(styles.badge, styles["b-REVIEW"])}>예시 카탈로그</span> : <span className={cx(styles.small, styles.muted)}>{g.curriculum}</span>}>
      <div className={styles.facts}>
        <div className={styles.row} style={{ flexWrap: "wrap", gap: 12 }}>
          <div className={styles.seg} role="group" aria-label="선택과목을 들을 학년">
            {[2, 3].map((n) => (
              <button key={n} type="button" className={grade === n ? styles.segActive : undefined} aria-pressed={grade === n} onClick={() => setGrade(n)}>{n}학년 과목</button>
            ))}
          </div>
          <button type="button" className={cx(styles.btn, styles.btnDark)} disabled={busy} onClick={() => void run()}>{busy ? "계산 중…" : rec ? "다시 추천 받기" : "추천 받기"}</button>
        </div>
        <p className={cx(styles.small, styles.muted)} style={{ margin: 0 }}>
          희망 진로와 아래 과목별 흥미·성취·이수 여부를 바탕으로 계산해요. 가중치: {weights}. 있는 지표만 써서 계산하고, 지표가 2개 미만이거나 진로·흥미가 모두 없으면 점수를 내지 않아요.
        </p>
        {error && <p className={styles.error} role="alert">{error}</p>}
        {rec && (
          <p className={cx(styles.small, styles.muted)} style={{ margin: 0 }}>
            마지막 추천: {formatDateLabel(todayKst(new Date(rec.generatedAt)))} {formatHm(rec.generatedAt)} · {rec.input.grade}학년 과목 · 알고리즘 {rec.algorithmVersion}
            {!rec.currentCatalog ? " · 이전 카탈로그 기준이에요. 다시 추천 받아 보세요." : ""}
          </p>
        )}
        {rec && rec.result.status === "needs_input" && <Placeholder>{rec.result.message}</Placeholder>}
      </div>
    </Card>
  );
}

function Results({ rec, names }: { rec: SubjectRecommendationView; names: Record<string, string> }) {
  const r = rec.result;
  return (
    <>
      <div className={styles.grid3}>
        {r.recommendations.length === 0
          ? <Card title="추천 과목" className={styles.span2}><Placeholder>{r.message ?? "추천할 과목이 없어요."}</Placeholder></Card>
          : r.recommendations.map((c, i) => <RecommendedSubject key={c.subjectCode} c={c} rank={i + 1} />)}
        {r.recommendations.length > 0 && r.recommendations.length < 3 && (
          <Card title="추천이 적은 이유"><p className={cx(styles.small, styles.muted)}>기준 점수(0.5) 이상인 과목만 보여 줘요. 억지로 채우지 않아요.</p></Card>
        )}
      </div>
      <div className={styles.grid3}>
        <Card title="적합도 비교" extra={<span className={cx(styles.small, styles.muted)}>추천 과목 · 지표별(0~1)</span>}>
          {r.recommendations.length === 0 ? <Placeholder>추천 과목이 생기면 보여 드려요.</Placeholder> : <Radar items={r.recommendations} />}
        </Card>
        <Card title="추천 과목 조합 경로" className={styles.span2} extra={<span className={cx(styles.small, styles.muted)}>희망 진로별 · 상위 3개</span>}>
          {r.paths.length === 0 ? <Placeholder>이수 가능한 과목이 절반 이상인 경로가 없어요. 진로·이수 과목을 확인해 주세요.</Placeholder>
            : <div style={{ display: "grid", gap: 10 }}>{r.paths.map((p) => <PathRow key={`${p.careerCode}-${p.name}`} p={p} names={names} />)}</div>}
        </Card>
      </div>
      <Card title="전체 후보 과목" extra={<span className={cx(styles.small, styles.muted)}>적합 점수 높은 순</span>}>
        <div className={styles.tableWrap}>
          <table className={styles.table}>
            <thead><tr><th>과목</th>{METRICS.map((m) => <th key={m.key} className={styles.num}>{m.label}</th>)}<th className={styles.num}>적합 점수(참고)</th><th>비고</th></tr></thead>
            <tbody>
              {r.candidates.map((c) => (
                <tr key={c.subjectCode}>
                  <td><b>{c.name}</b> <span className={cx(styles.small, styles.muted)}>{c.group}</span></td>
                  {METRICS.map((m) => <td key={m.key} className={styles.num}>{metricText(c, m.key)}</td>)}
                  <td className={styles.num}><b>{c.score === null ? "-" : c.score.toFixed(2)}</b></td>
                  <td className={cx(styles.small, styles.muted)}>{c.score === null ? c.engagementNote ?? "근거 부족" : c.fewSignals ? "근거 적음(지표 2개)" : c.engagementNote ?? ""}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        {r.excluded.length > 0 && (
          <details style={{ marginTop: 10 }}>
            <summary className={cx(styles.small, styles.muted)} style={{ cursor: "pointer" }}>후보에서 뺀 과목 {r.excluded.length}개</summary>
            <ul className={cx(styles.small, styles.muted)} style={{ paddingLeft: 18, margin: "8px 0 0", display: "grid", gap: 4 }}>
              {r.excluded.map((x) => <li key={x.subjectCode}>{x.name} — {x.reason}</li>)}
            </ul>
          </details>
        )}
      </Card>
    </>
  );
}

function metricText(c: SubjectCandidate, key: MetricKey): string {
  const v = c[key];
  if (key === "career" && v !== null) return c.careerLevel ? `${LEVEL_TEXT[c.careerLevel]} ${v.toFixed(1)}` : "0";
  if (key === "engagement" && v === null) return c.engagementNote ? "부족" : "-";
  return v === null ? "-" : v.toFixed(2);
}

function RecommendedSubject({ c, rank }: { c: SubjectCandidate; rank: number }) {
  return (
    <Card title={<>{rank}. {c.name}</>} extra={c.fewSignals ? <span className={cx(styles.badge, styles["b-ESTIMATE"])}>근거 적음</span> : <span className={cx(styles.small, styles.muted)}>{c.group}</span>}>
      <div className={styles.facts}>
        <div>
          <span className={cx(styles.small, styles.muted)}>적합 점수(참고)</span>
          <div style={{ fontSize: 30, fontWeight: 800, fontVariantNumeric: "tabular-nums" }}>{c.score?.toFixed(2)}</div>
        </div>
        <div style={{ display: "grid", gap: 6 }}>
          {METRICS.map((m) => {
            const v = c[m.key];
            return (
              <div key={m.key}>
                <div className={styles.row} style={{ justifyContent: "space-between" }}>
                  <span className={styles.small}>{m.label}</span>
                  <span className={cx(styles.small, styles.num)}>{metricText(c, m.key)}</span>
                </div>
                <span className={styles.bar} style={{ display: "block" }}><span style={{ width: `${(v ?? 0) * 100}%`, background: v === null ? "transparent" : m.color }} /></span>
              </div>
            );
          })}
        </div>
        {c.reasons.length > 0 && <p className={styles.quote} style={{ margin: 0 }}>{c.reasons.join(" · ")}</p>}
      </div>
    </Card>
  );
}

function PathRow({ p, names }: { p: SubjectPathView; names: Record<string, string> }) {
  return (
    <div className={styles.suggest} style={{ background: "#f4f5fa" }}>
      <div className={styles.row} style={{ justifyContent: "space-between", flexWrap: "wrap" }}>
        <strong>{p.careerName} · {p.name}</strong>
        <span className={styles.small}>적합 점수 <b>{p.score.toFixed(2)}</b>(참고) · 이수 가능 {formatPercent(p.availableRatio)}</span>
      </div>
      <div className={styles.chips}>
        {p.subjectCodes.map((code, i) => <span key={code} className={styles.chip} style={{ cursor: "default", display: "inline-grid", placeItems: "center" }}>{p.subjectNames[i] ?? names[code] ?? code}</span>)}
      </div>
    </div>
  );
}

/** 추천 과목의 네 지표를 겹쳐 보여 주는 레이더(없는 지표는 0으로 그리되 표에서 "-"로 구분) */
function Radar({ items }: { items: readonly SubjectCandidate[] }) {
  const size = 240, cx0 = 120, cy0 = 118, r = 82;
  const colors = ["#5b4fe0", "#1fae8c", "#f08c3a"];
  const point = (i: number, v: number) => {
    const a = -Math.PI / 2 + (i * 2 * Math.PI) / METRICS.length;
    return [cx0 + Math.cos(a) * r * v, cy0 + Math.sin(a) * r * v] as const;
  };
  return (
    <div>
      <svg viewBox={`0 0 ${size} ${size}`} className={styles.chart} role="img" aria-label="추천 과목 지표 비교">
        {[0.25, 0.5, 0.75, 1].map((lv) => (
          <polygon key={lv} points={METRICS.map((_, i) => point(i, lv).join(",")).join(" ")} fill="none" stroke="#e3e6ef" />
        ))}
        {METRICS.map((m, i) => {
          const [x, y] = point(i, 1);
          const [lx, ly] = point(i, 1.2);
          return <g key={m.key}><line x1={cx0} y1={cy0} x2={x} y2={y} stroke="#e3e6ef" />
            <text x={lx} y={ly + 4} textAnchor="middle" fontSize="10.5" fill="#6b7088">{m.label}</text></g>;
        })}
        {items.map((c, k) => (
          <polygon key={c.subjectCode} points={METRICS.map((m, i) => point(i, c[m.key] ?? 0).join(",")).join(" ")}
            fill={colors[k]} fillOpacity={0.14} stroke={colors[k]} strokeWidth={2} />
        ))}
      </svg>
      <div className={styles.row} style={{ justifyContent: "center", gap: 12, flexWrap: "wrap" }}>
        {items.map((c, k) => <span key={c.subjectCode} className={styles.small}><span style={{ color: colors[k] }}>●</span> {c.name}</span>)}
      </div>
    </div>
  );
}

function SelfReportCard({ g, onSaved }: { g: SubjectGuidanceView; onSaved: (g: SubjectGuidanceView) => void }) {
  const { api } = useStudent();
  const toDrafts = (reports: readonly SubjectSelfReport[]) => Object.fromEntries(reports.map((r) => [r.subjectCode, {
    interest: r.interest === null ? "" : String(r.interest), scale: r.achievementScale ?? "", value: r.achievementValue ?? "", completed: r.completed,
  } satisfies Draft]));
  const [drafts, setDrafts] = useState<Record<string, Draft>>(() => toDrafts(g.selfReports));
  const [group, setGroup] = useState<string>("전체");
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const groups = ["전체", ...Array.from(new Set(g.subjects.map((s) => s.group)))];
  const shown = g.subjects.filter((s) => group === "전체" || s.group === group);
  const names = Object.fromEntries(g.subjects.map((s) => [s.code, s.name]));

  function edit(code: string, patch: Partial<Draft>) {
    setMsg(null);
    setDrafts((d) => ({ ...d, [code]: { ...(d[code] ?? emptyDraft), ...patch } }));
  }
  async function save() {
    const items: SubjectSelfReport[] = [];
    for (const s of g.subjects) {
      const d = drafts[s.code];
      if (!d || (!d.interest && !d.scale && !d.completed)) continue;
      if (d.scale && !d.value.trim()) { setMsg(`${s.name}: 성취 값을 입력하거나 척도를 비워 주세요.`); return; }
      items.push({ subjectCode: s.code, interest: d.interest ? Number(d.interest) : null, achievementScale: d.scale || null,
        achievementValue: d.scale ? d.value.trim().toUpperCase() : null, completed: d.completed });
    }
    setBusy(true);
    try { const next = await api.saveSelfReports(items); onSaved(next); setDrafts(toDrafts(next.selfReports)); setMsg("저장했어요. 추천 받기를 다시 누르면 반영돼요."); }
    catch (e) { setMsg(e instanceof Error ? e.message : "저장하지 못했어요."); }
    finally { setBusy(false); }
  }
  return (
    <Card title="과목별 흥미·성취 입력" extra={<span className={cx(styles.small, styles.muted)}>흥미는 웹캠으로 판단하지 않고 직접 입력한 값만 써요</span>}>
      <div className={styles.facts}>
        <div className={styles.chips} role="group" aria-label="교과 묶음">
          {groups.map((x) => <button key={x} type="button" className={cx(styles.chip, group === x && styles.chipActive)} aria-pressed={group === x} onClick={() => setGroup(x)}>{x}</button>)}
        </div>
        <div className={styles.tableWrap}>
          <table className={styles.table}>
            <thead><tr><th>과목</th><th>개설 학년</th><th>흥미(1~5)</th><th>성취</th><th>이수함</th></tr></thead>
            <tbody>
              {shown.map((s) => <SelfReportRow key={s.code} s={s} d={drafts[s.code] ?? emptyDraft} names={names} onEdit={(p) => edit(s.code, p)} />)}
            </tbody>
          </table>
        </div>
        <div className={styles.row} style={{ justifyContent: "space-between", flexWrap: "wrap" }}>
          <span className={cx(styles.small, styles.muted)}>성취는 점수(0~100) 또는 성취도(A~E) 중 하나로 넣어요. 이수한 과목과 선수 과목 정보로 후보를 걸러요.</span>
          <button type="button" className={cx(styles.btn, styles.btnPrimary)} disabled={busy} onClick={() => void save()}>{busy ? "저장 중…" : "입력 저장"}</button>
        </div>
        {msg && <p className={cx(styles.small, styles.muted)} role="status" style={{ margin: 0 }}>{msg}</p>}
      </div>
    </Card>
  );
}

function SelfReportRow({ s, d, names, onEdit }: { s: CatalogSubjectView; d: Draft; names: Record<string, string>; onEdit: (p: Partial<Draft>) => void }) {
  return (
    <tr>
      <td>
        <b>{s.name}</b> <span className={cx(styles.small, styles.muted)}>{s.group}</span>
        {s.prerequisites.length > 0 && <div className={cx(styles.small, styles.muted)}>선수: {s.prerequisites.map((p) => names[p] ?? p).join(", ")}</div>}
      </td>
      <td className={styles.small}>{s.grades.map((x) => `${x}학년`).join("·")}</td>
      <td>
        <div className={styles.chips} role="radiogroup" aria-label={`${s.name} 흥미`}>
          {[1, 2, 3, 4, 5].map((n) => (
            <button key={n} type="button" role="radio" aria-checked={d.interest === String(n)} className={cx(styles.chip, d.interest === String(n) && styles.chipActive)}
              style={{ height: 28, width: 32, padding: 0 }} onClick={() => onEdit({ interest: d.interest === String(n) ? "" : String(n) })}>{n}</button>
          ))}
        </div>
      </td>
      <td>
        <div className={styles.row} style={{ flexWrap: "nowrap", gap: 6 }}>
          <select className={styles.select} value={d.scale} aria-label={`${s.name} 성취 척도`}
            onChange={(e) => onEdit({ scale: e.target.value as Draft["scale"], value: "" })}>
            <option value="">입력 안 함</option>
            <option value="SCORE_100">점수</option>
            <option value="LEVEL_AE">성취도</option>
          </select>
          {d.scale === "SCORE_100" && <input className={styles.input} style={{ width: 72 }} type="number" min={0} max={100} value={d.value} aria-label={`${s.name} 점수`} onChange={(e) => onEdit({ value: e.target.value })} />}
          {d.scale === "LEVEL_AE" && (
            <select className={styles.select} value={d.value} aria-label={`${s.name} 성취도`} onChange={(e) => onEdit({ value: e.target.value })}>
              <option value="">-</option>{["A", "B", "C", "D", "E"].map((x) => <option key={x} value={x}>{x}</option>)}
            </select>
          )}
        </div>
      </td>
      <td><input type="checkbox" checked={d.completed} aria-label={`${s.name} 이수함`} onChange={(e) => onEdit({ completed: e.target.checked })} /></td>
    </tr>
  );
}

/** 지금 있는 실제 학습 데이터(이번 달 과목별 학습 행동) — 추천의 "학습 몰입(보조)" 지표 근거 */
function BehaviorCard() {
  const { api, today } = useStudent();
  const [load, reload] = useLoad(() => api.monthly(monthOf(today)), [api, today]);
  return (
    <Card title="과목별 학습 행동" extra={<span className={cx(styles.small, styles.muted)}>이번 달 · 보조 지표</span>}>
      <LoadView load={load} onRetry={reload}>
        {(r) => r.subjects.length === 0 ? <Placeholder>과목을 지정한 학습 기록이 없어요. 학습하기에서 과목을 고르고 공부하면 쌓여요.</Placeholder> : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th>학습 과목</th><th className={styles.num}>순공시간</th><th className={styles.num}>비율</th><th>몰입 관찰 비율(AI 추정)</th></tr></thead>
              <tbody>
                {r.subjects.map((s) => (
                  <tr key={s.subjectId ?? "none"}>
                    <td>{s.name ?? "과목 미지정"}</td>
                    <td className={styles.num}>{formatDuration(s.netStudySeconds)}</td>
                    <td className={styles.num}>{formatPercent(s.share)}</td>
                    <td>
                      <div className={styles.row} style={{ flexWrap: "nowrap" }}>
                        <span className={styles.bar} style={{ flex: 1, minWidth: 60 }}><span style={{ width: `${(s.focusRate ?? 0) * 100}%`, background: "#3e7bfa" }} /></span>
                        <span className={styles.num}>{formatPercent(s.focusRate)}</span>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </LoadView>
      <p className={cx(styles.small, styles.muted)}>학습 몰입은 난이도·컨디션의 영향을 받는 보조 지표예요. 관련 과목 순공이 3시간 이상일 때만 추천에 쓰고, 내 평소 비율과 비교해요.</p>
    </Card>
  );
}
