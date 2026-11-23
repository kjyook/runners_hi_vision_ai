"use client";

import type { AvailabilityWindow } from "@runners-high/contracts";
import Link from "next/link";
import { useEffect, useState } from "react";
import { WEEKDAY_TEXT } from "../../../lib/student-nav/view";
import styles from "../nav.module.css";
import { useStudent } from "../student-shell";
import { Card, cx, LoadView, useLoad } from "../ui";

interface Row { readonly id: number; weekday: number; start: string; end: string }

let seq = 0;
const hm = (t: string) => t.slice(0, 5);

/** 설정(SPEC-017): 요일별 공부 가능 시간(루틴 생성에 사용), 계정·개발 도구 */
export function SettingsView() {
  const { api, me } = useStudent();
  const [load, reload] = useLoad(() => api.availabilities(), [api]);
  return (
    <div className={styles.grid2}>
      <LoadView load={load} onRetry={reload}>{(ws) => <AvailabilityCard initial={ws} onSaved={reload} />}</LoadView>
      <div className={styles.stack}>
        <Card title="계정">
          <p><b>{me.name}</b> <span className={styles.muted}>{me.institutionName ?? ""}</span></p>
          <p className={cx(styles.small, styles.muted)}>지금은 개발용 학생 토큰으로 로그인해요. 실제 로그인은 공용 계정 체계를 확인한 뒤 연결해요.</p>
        </Card>
        <Card title="개인정보">
          <ul className={cx(styles.small, styles.muted)} style={{ paddingLeft: 18, margin: 0, display: "grid", gap: 6 }}>
            <li>계획·진도·메모·진단·진로 정보는 나만 볼 수 있어요. 감독관에게 보이지 않아요.</li>
            <li>휴식·이석·폰 사용 기록으로 자동 불이익은 없어요.</li>
            <li>AI 지표는 자세로 추정한 값이며 성적·흥미·감정을 직접 측정하지 않아요.</li>
          </ul>
        </Card>
        <Card title="개발 도구">
          <Link href="/student/capture" className={cx(styles.btn, styles.btnSm)} style={{ display: "inline-grid", placeItems: "center" }}>카메라 전송 테스트 화면</Link>
        </Card>
      </div>
    </div>
  );
}

function AvailabilityCard({ initial, onSaved }: { initial: AvailabilityWindow[]; onSaved: () => void }) {
  const { api } = useStudent();
  const [rows, setRows] = useState<Row[]>([]);
  const [msg, setMsg] = useState<string | null>(null);
  useEffect(() => {
    setRows(initial.map((w) => ({ id: ++seq, weekday: w.weekday, start: hm(w.start), end: hm(w.end) })));
  }, [initial]);

  function update(id: number, patch: Partial<Row>) {
    setRows((rs) => rs.map((r) => (r.id === id ? { ...r, ...patch } : r)));
  }
  function add(weekday: number) {
    setRows((rs) => [...rs, { id: ++seq, weekday, start: "19:00", end: "22:00" }]);
  }
  function copyWeekdays() {
    const mon = rows.filter((r) => r.weekday === 1);
    if (mon.length === 0) { setMsg("월요일 시간을 먼저 넣어 주세요."); return; }
    setRows((rs) => [...rs.filter((r) => r.weekday === 1 || r.weekday > 5),
      ...[2, 3, 4, 5].flatMap((d) => mon.map((m) => ({ id: ++seq, weekday: d, start: m.start, end: m.end })))]);
  }
  async function save() {
    setMsg(null);
    if (rows.some((r) => r.end <= r.start)) { setMsg("끝 시각은 시작 시각보다 늦어야 해요."); return; }
    try {
      await api.saveAvailabilities(rows.map((r) => ({ weekday: r.weekday, start: r.start, end: r.end })));
      setMsg("저장했어요.");
      onSaved();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : "저장하지 못했습니다.");
    }
  }

  return (
    <Card title="공부 가능 시간" extra={
      <span className={styles.row}>
        <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={copyWeekdays}>월요일 → 평일 복사</button>
        <button type="button" className={cx(styles.btn, styles.btnSm, styles.btnPrimary)} onClick={() => void save()}>저장</button>
      </span>}>
      <p className={cx(styles.small, styles.muted)} style={{ marginTop: 0 }}>오늘의 루틴은 이 시간 안에서 학습·휴식 블록을 만들어요.</p>
      <div className={styles.planList}>
        {[1, 2, 3, 4, 5, 6, 7].map((d) => (
          <div key={d} className={styles.planItem}>
            <div>
              <h3>{WEEKDAY_TEXT[d - 1]}요일</h3>
              <div className={styles.planMeta} style={{ flexDirection: "column", alignItems: "flex-start" }}>
                {rows.filter((r) => r.weekday === d).map((r) => (
                  <span key={r.id} className={styles.row}>
                    <input className={styles.input} type="time" value={r.start} onChange={(e) => update(r.id, { start: e.target.value })} aria-label={`${WEEKDAY_TEXT[d - 1]} 시작`} />
                    ~
                    <input className={styles.input} type="time" value={r.end} onChange={(e) => update(r.id, { end: e.target.value })} aria-label={`${WEEKDAY_TEXT[d - 1]} 끝`} />
                    <button type="button" className={cx(styles.btn, styles.btnSm, styles.btnDanger)} onClick={() => setRows((rs) => rs.filter((x) => x.id !== r.id))}>삭제</button>
                  </span>
                ))}
                {rows.every((r) => r.weekday !== d) && <span>쉬는 날</span>}
              </div>
            </div>
            <div className={styles.planActions}><button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => add(d)}>+ 시간 추가</button></div>
          </div>
        ))}
      </div>
      {msg && <p className={cx(styles.small, styles.muted)} role="status">{msg}</p>}
    </Card>
  );
}
