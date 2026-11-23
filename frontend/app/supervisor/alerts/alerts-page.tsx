"use client";

import type { StudentDetailResponse, SupervisorAlert } from "@runners-high/contracts";
import { useEffect, useMemo, useState } from "react";
import { formatKstDateTime } from "../../../lib/supervisor/format";
import { REASON_LABEL } from "../../../lib/supervisor/labels";
import { alertTitle } from "../../../lib/supervisor/view";
import { EvidenceImage } from "../evidence-image";
import { useSupervisor } from "../supervisor-shell";
import styles from "../supervisor.module.css";
import { cx, Placeholder } from "../ui";

/** 이상행동 기록(SPEC-016): 알림 목록(미확인/전체·확인 처리) + 선택 학생의 비몰입 이벤트와 근거 이미지 */
export function AlertsPage() {
  const { live, overview, focusStudentId, setFocusStudentId } = useSupervisor();
  const [filter, setFilter] = useState<"OPEN" | "ALL">("OPEN");
  const [pending, setPending] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);

  // 선택한 반 학생의 알림만 보여 준다(반 정보가 없으면 전체)
  const memberIds = useMemo(() => overview ? new Set(overview.students.map((s) => s.studentId)) : null, [overview]);
  const inClass = live.alerts.filter((a) => !memberIds || memberIds.has(a.studentId));
  const rows = [...(filter === "OPEN" ? inClass.filter((a) => !a.acknowledged) : inClass)]
    .sort((a, b) => b.occurredAt.localeCompare(a.occurredAt));

  async function acknowledge(a: SupervisorAlert) {
    setPending(a.alertId);
    setError(null);
    try { await live.acknowledge(a.alertId); }
    catch (e) { setError(e instanceof Error ? e.message : "확인 처리에 실패했습니다."); }
    finally { setPending(null); }
  }

  return (
    <div className={styles.dashGrid}>
      <section className={styles.card} aria-labelledby="alerts-title">
        <div className={styles.cardHead}>
          <h2 id="alerts-title">알림 기록</h2>
          <span style={{ flex: 1 }} />
          <div className={styles.filterBar} role="group" aria-label="알림 필터">
            {(["OPEN", "ALL"] as const).map((f) => (
              <button key={f} type="button" className={cx(styles.chip, filter === f && styles.chipActive)} aria-pressed={filter === f} onClick={() => setFilter(f)}>
                {f === "OPEN" ? "미확인" : "전체"}
              </button>
            ))}
          </div>
        </div>
        <p className={cx(styles.muted, styles.small)}>비몰입 지속·상태 확인 필요 알림입니다. 같은 학생·같은 종류는 10분 안에 다시 알리지 않습니다. 자동 제재는 없습니다.</p>
        {error && <Placeholder error>{error}</Placeholder>}
        {rows.length === 0 ? <Placeholder>{filter === "OPEN" ? "확인할 알림이 없습니다." : "알림이 없습니다."}</Placeholder> : (
          <div className={styles.alertList}>
            {rows.map((a) => (
              <div key={a.alertId} className={cx(styles.alertItem, a.studentId === focusStudentId && styles.alertItemActive)}>
                <span className={cx(styles.badge, styles[a.alertType === "CHECK_NEEDED" ? "s-CHECK_NEEDED" : `s-${a.reason ?? "CHECK_NEEDED"}`])}>{alertTitle(a)}</span>
                <button type="button" className={styles.link} style={{ textAlign: "left" }} onClick={() => setFocusStudentId(a.studentId)}>
                  <b>{a.studentName ?? `학생 ${a.studentId}`}</b> · {formatKstDateTime(a.occurredAt)}
                  <br /><span className={cx(styles.muted, styles.small)}>{a.message} · 근거 이미지 {a.evidenceImageRefs.length}장</span>
                </button>
                {a.acknowledged ? (
                  <span className={cx(styles.muted, styles.small)}>✓ 확인됨 {formatKstDateTime(a.acknowledgedAt)}</span>
                ) : (
                  <button type="button" className={cx(styles.btn, styles.btnPrimary, styles.btnSm)} disabled={pending === a.alertId}
                    onClick={() => void acknowledge(a)} aria-label={`${a.studentName ?? a.studentId} 알림 확인 처리`}>확인 처리</button>
                )}
              </div>
            ))}
          </div>
        )}
      </section>
      <StudentEvents studentId={focusStudentId} onClose={() => setFocusStudentId(null)} />
    </div>
  );
}

function StudentEvents({ studentId, onClose }: { studentId: number | null; onClose: () => void }) {
  const { api, live } = useSupervisor();
  const [detail, setDetail] = useState<StudentDetailResponse | null>(null);
  const [error, setError] = useState<string | null>(null);
  const alertsKey = live.alerts.filter((a) => a.studentId === studentId).map((a) => `${a.alertId}:${a.acknowledged}`).join(",");

  useEffect(() => {
    let cancelled = false;
    setError(null);
    if (studentId === null) { setDetail(null); return; }
    api.student(studentId).then((d) => { if (!cancelled) setDetail(d); })
      .catch((e: unknown) => { if (!cancelled) setError(e instanceof Error ? e.message : "학생 기록을 불러오지 못했습니다."); });
    return () => { cancelled = true; };
  }, [api, studentId, alertsKey]);

  if (studentId === null) return <section className={styles.card}><Placeholder>알림을 누르면 그 학생의 비몰입 기록과 근거 이미지가 나타납니다.</Placeholder></section>;
  const name = detail?.student.name ?? `학생 ${studentId}`;
  return (
    <section className={styles.card} aria-labelledby="events-title">
      <div className={styles.cardHead}>
        <h2 id="events-title">{name} 이상행동 기록</h2>
        <span style={{ flex: 1 }} />
        <button type="button" className={styles.closeBtn} aria-label="닫기" onClick={onClose}>✕</button>
      </div>
      {error ? <Placeholder error>{error}</Placeholder> : !detail ? <Placeholder>불러오는 중…</Placeholder>
        : detail.recentEvents.length === 0 ? <Placeholder>최근 비몰입 기록이 없습니다.</Placeholder> : (
          <div className={styles.alertList}>
            {detail.recentEvents.map((ev) => (
              <div key={ev.eventId}>
                <p style={{ margin: "8px 0" }}>
                  <b>{REASON_LABEL[ev.reason]}</b> · {formatKstDateTime(ev.startedAt)} 시작 · {formatKstDateTime(ev.confirmedAt)} 확정
                  {ev.endedAt ? ` · ${formatKstDateTime(ev.endedAt)} 종료` : " · 진행 중"}
                </p>
                {ev.images.length === 0 ? <p className={cx(styles.muted, styles.small)}>근거 이미지 없음</p> : (
                  <div className={styles.evidence}>
                    {ev.images.map((img) => <EvidenceImage key={img.imageRef} api={api} image={img} studentName={name} />)}
                  </div>
                )}
              </div>
            ))}
          </div>
        )}
    </section>
  );
}
