import type { AssessmentResultView, AssessmentTypeScore, AssessmentView as AssessmentData } from "@runners-high/contracts";
import { useState } from "react";
import styles from "./nav.module.css";
import { useStudent } from "./shell";
import { Card, cx, EstimateNote, LoadView, Ring, useLoad } from "./ui";
import { formatDateLabel, formatHm, todayKst } from "./view";

// 학습 성향 진단(SPEC-017 WI-09, SPEC-018-WI-07): 4지선다 문항 → 유형별 점수 → 상위 성향 3가지.
// 문항·채점표는 서버의 버전 붙은 자료 파일에서 온다. 예시 자료면 화면에 "예시" 로 표시한다. 결과는 나만 본다.

const TYPE_COLORS = ["#5b4fe0", "#1fae8c", "#3e7bfa", "#f08c3a", "#d6589b", "#8a8fa6"];

export function AssessmentView() {
  const { api } = useStudent();
  const [load, reload] = useLoad(() => api.assessment(), [api]);
  return <LoadView load={load} onRetry={reload}>{(d) => <Assessment data={d} onSaved={reload} />}</LoadView>;
}

function Assessment({ data, onSaved }: { data: AssessmentData; onSaved: () => void }) {
  const [retake, setRetake] = useState(false);
  const [fresh, setFresh] = useState<AssessmentResultView | null>(null);
  const latest = fresh ?? data.latest;
  const showForm = retake || !latest;
  return (
    <div className={styles.stack}>
      {data.example && <EstimateNote>{data.notice}</EstimateNote>}
      <div className={styles.grid2}>
        {showForm
          ? <AssessmentForm data={data} onDone={(r) => { setFresh(r); setRetake(false); onSaved(); }} onCancel={latest ? () => setRetake(false) : undefined} />
          : <AssessmentResult result={latest} example={data.example} onRetake={() => setRetake(true)} />}
        <div className={styles.stack}>
          {showForm && latest ? <AssessmentResult result={latest} example={data.example} compact /> : <GuideCard data={data} />}
          <HistoryCard history={data.history} />
        </div>
      </div>
    </div>
  );
}

function AssessmentForm({ data, onDone, onCancel }: { data: AssessmentData; onDone: (r: AssessmentResultView) => void; onCancel?: () => void }) {
  const { api } = useStudent();
  const [index, setIndex] = useState(0);
  const [answers, setAnswers] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const q = data.questions[index]!;
  const total = data.questions.length;
  const answered = data.questions.filter((x) => answers[x.id]).length;
  const last = index === total - 1;

  function pick(optionId: string) {
    setAnswers((a) => ({ ...a, [q.id]: optionId }));
    if (!last) setTimeout(() => setIndex((i) => Math.min(i + 1, total - 1)), 180);
  }

  async function submit() {
    setBusy(true);
    setError(null);
    try {
      onDone(await api.submitAssessment({ version: data.version, answers }));
    } catch (e) {
      setError(e instanceof Error ? e.message : "제출하지 못했어요.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card title={data.title} extra={<span className={cx(styles.small, styles.muted)}>{answered}/{total} 응답</span>}>
      <div className={styles.facts}>
        <span className={styles.bar} aria-hidden="true"><span style={{ width: `${(answered / total) * 100}%`, background: "#5b4fe0" }} /></span>
        <p className={cx(styles.small, styles.muted)} style={{ margin: 0 }}>문항 {index + 1} / {total}</p>
        <h3 style={{ margin: "4px 0 6px", fontSize: 18 }}>{q.text}</h3>
        <div role="radiogroup" aria-label={q.text} style={{ display: "grid", gap: 8 }}>
          {q.options.map((o, i) => {
            const active = answers[q.id] === o.id;
            return (
              <button key={o.id} type="button" role="radio" aria-checked={active} onClick={() => pick(o.id)}
                className={cx(styles.btn, active && styles.btnDark)}
                style={{ justifyContent: "flex-start", textAlign: "left", height: "auto", minHeight: 46, padding: "10px 14px", whiteSpace: "normal" }}>
                <b style={{ marginRight: 8 }}>{"①②③④⑤⑥"[i]}</b>{o.text}
              </button>
            );
          })}
        </div>
        <div className={styles.row} style={{ justifyContent: "space-between", marginTop: 6 }}>
          <div className={styles.row}>
            <button type="button" className={styles.btn} disabled={index === 0} onClick={() => setIndex((i) => i - 1)}>이전</button>
            <button type="button" className={styles.btn} disabled={last || !answers[q.id]} onClick={() => setIndex((i) => i + 1)}>다음</button>
            {onCancel && <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={onCancel}>취소</button>}
          </div>
          <button type="button" className={cx(styles.btn, styles.btnPrimary)} disabled={busy || answered < total} onClick={() => void submit()}>
            {busy ? "채점 중…" : "결과 보기"}
          </button>
        </div>
        {answered < total && last && <p className={cx(styles.small, styles.muted)}>답하지 않은 문항이 {total - answered}개 있어요.</p>}
        {error && <p className={styles.error} role="alert">{error}</p>}
        <div className={styles.chips} aria-label="문항 이동">
          {data.questions.map((x, i) => (
            <button key={x.id} type="button" className={cx(styles.chip, i === index && styles.chipActive)} style={{ height: 28, padding: "0 10px", opacity: answers[x.id] || i === index ? 1 : 0.55 }}
              aria-label={`문항 ${i + 1}${answers[x.id] ? " (응답함)" : ""}`} onClick={() => setIndex(i)}>{i + 1}</button>
          ))}
        </div>
      </div>
    </Card>
  );
}

function AssessmentResult({ result, example, onRetake, compact = false }: { result: AssessmentResultView; example: boolean; onRetake?: () => void; compact?: boolean }) {
  const top = result.top[0];
  return (
    <Card title={compact ? "지난 진단 결과" : "나의 학습 성향"}
      extra={<span className={cx(styles.small, styles.muted)}>{formatDateLabel(todayKst(new Date(result.submittedAt)))} {formatHm(result.submittedAt)}</span>}>
      <div className={styles.facts}>
        {!compact && top && (
          <div className={styles.row} style={{ alignItems: "center", gap: 18, flexWrap: "wrap" }}>
            <Ring value={top.ratio} label={top.label} size={140} />
            <div style={{ flex: 1, minWidth: 180 }}>
              <span className={cx(styles.badge, styles["b-GOOD"])}>가장 두드러진 성향</span>
              <h3 style={{ margin: "8px 0 4px", fontSize: 22 }}>{top.label}</h3>
              <p className={styles.muted} style={{ margin: 0 }}>{top.description}</p>
            </div>
          </div>
        )}
        <div style={{ display: "grid", gap: 10 }}>
          {result.top.map((t, i) => <TypeRow key={t.code} t={t} rank={i + 1} color={TYPE_COLORS[i] ?? "#8a8fa6"} />)}
        </div>
        {!compact && (
          <details>
            <summary className={cx(styles.small, styles.muted)} style={{ cursor: "pointer" }}>모든 성향 점수 보기</summary>
            <table className={styles.table} style={{ marginTop: 8 }}>
              <thead><tr><th>성향</th><th className={styles.num}>점수</th><th className={styles.num}>비율</th></tr></thead>
              <tbody>{result.scores.map((t) => (
                <tr key={t.code}><td>{t.label}</td><td className={styles.num}>{t.points}/{t.maxPoints}</td><td className={styles.num}>{Math.round(t.ratio * 100)}%</td></tr>
              ))}</tbody>
            </table>
          </details>
        )}
        {!result.currentVersion && <p className={cx(styles.small, styles.muted)}>이전 문항으로 낸 결과예요. 새 문항으로 다시 진단할 수 있어요.</p>}
        <p className={cx(styles.small, styles.muted)} style={{ margin: 0 }}>
          비율은 각 성향에서 받을 수 있는 최대 점수 대비 내 점수예요.{example ? " 예시 문항이라 참고로만 봐 주세요." : ""} 진단 결과는 나만 볼 수 있어요.
        </p>
        {onRetake && <button type="button" className={cx(styles.btn, styles.btnPrimary)} onClick={onRetake}>다시 진단하기</button>}
      </div>
    </Card>
  );
}

function TypeRow({ t, rank, color }: { t: AssessmentTypeScore; rank: number; color: string }) {
  return (
    <div>
      <div className={styles.row} style={{ justifyContent: "space-between" }}>
        <strong>{rank}. {t.label}</strong>
        <span className={styles.num}>{Math.round(t.ratio * 100)}%</span>
      </div>
      <span className={styles.bar} style={{ display: "block", marginTop: 4 }}><span style={{ width: `${t.ratio * 100}%`, background: color }} /></span>
      <p className={cx(styles.small, styles.muted)} style={{ margin: "4px 0 0" }}>{t.description}</p>
    </div>
  );
}

function GuideCard({ data }: { data: AssessmentData }) {
  return (
    <Card title="진단 안내" extra={data.example ? <span className={cx(styles.badge, styles["b-REVIEW"])}>예시 문항</span> : undefined}>
      <ul className={cx(styles.small, styles.muted)} style={{ paddingLeft: 18, margin: 0, display: "grid", gap: 6 }}>
        <li>{data.questions.length}개 문항에 4개 보기 중 나와 가장 가까운 것을 골라요. 정답은 없어요.</li>
        <li>결과는 상위 성향 3가지를 비율로 보여 줘요.</li>
        <li>문항에는 버전이 붙어 있어 문항이 바뀌어도 이전 결과를 그대로 볼 수 있어요.</li>
        <li>진단 결과는 나만 볼 수 있고 감독관에게 보이지 않아요.</li>
      </ul>
    </Card>
  );
}

function HistoryCard({ history }: { history: readonly AssessmentResultView[] }) {
  if (history.length <= 1) return null;
  return (
    <Card title="최근 진단 기록">
      <ul style={{ listStyle: "none", padding: 0, margin: 0, display: "grid", gap: 8 }}>
        {history.map((h) => (
          <li key={h.resultId} className={styles.row} style={{ justifyContent: "space-between" }}>
            <span className={styles.small}>{formatDateLabel(todayKst(new Date(h.submittedAt)))}</span>
            <span className={styles.small}>{h.top.map((t) => t.label).join(" · ")}</span>
          </li>
        ))}
      </ul>
    </Card>
  );
}
