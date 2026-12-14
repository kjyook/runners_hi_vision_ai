import type { SupervisionAlert, SupervisionStudentDetail } from "@runners-high/contracts";
import { useEffect, useMemo, useState } from "react";
import { useSupervision } from "./shell";
import { RemotePhotoButton } from "../photo-relay/RemotePhotoButton.tsx";
import styles from "./supervisor.module.css";
import { cx, Placeholder } from "./ui";
import { alertMessage, alertTitle, BEHAVIOR_TEXT, formatDateTime } from "./view";

const EVIDENCE_TYPE_TEXT = { START: "시작", MIDDLE: "중간", CONFIRMATION: "확정" } as const;

/** 이상행동 기록: 알림 목록(미확인/전체·확인 처리) + 선택 학생의 비몰입 기록과 근거 사진 참조(ID·시각만, ADR-0009) */
export function AlertsPage() {
  const { alerts, overview, focusStudentId, setFocusStudentId, acknowledge } = useSupervision();
  const [selectedAlertId, setSelectedAlertId] = useState<string | null>(null);
  const [filter, setFilter] = useState<"OPEN" | "ALL">("OPEN");
  const [pending, setPending] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const names = useMemo(() => new Map((overview?.students ?? []).map((s) => [s.studentId, s.displayName])), [overview]);
  const memberIds = useMemo(() => overview ? new Set(overview.students.map((s) => s.studentId)) : null, [overview]);
  const inClass = alerts.filter((a) => !memberIds || memberIds.has(a.studentId));
  const selectedAlert = alerts.find(alert => alert.alertId === selectedAlertId && alert.studentId === focusStudentId);
  const rows = (filter === "OPEN" ? inClass.filter((a) => !a.acknowledged) : inClass);
  async function ack(a: SupervisionAlert) {
    setPending(a.alertId); setError(null);
    try { await acknowledge(a.alertId); }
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
        <p className={cx(styles.muted, styles.small)}>비몰입 지속·상태 확인 필요 알림입니다(실시간 지속 시간 기준). 같은 학생·같은 종류는 10분 안에 다시 알리지 않습니다. 자동 제재는 없습니다.</p>
        {error && <Placeholder error>{error}</Placeholder>}
        {rows.length === 0 ? <Placeholder>{filter === "OPEN" ? "확인할 알림이 없습니다." : "알림이 없습니다."}</Placeholder> : (
          <div className={styles.alertList}>
            {rows.map((a) => {
              const name = a.studentName ?? names.get(a.studentId) ?? a.studentId;
              return (
                <div key={a.alertId} className={cx(styles.alertItem, a.studentId === focusStudentId && styles.alertItemActive)}>
                  <span className={cx(styles.badge, styles[a.kind === "CHECK_NEEDED" ? "s-CHECK_NEEDED" : `s-${a.behavior ?? "CHECK_NEEDED"}`])}>{alertTitle(a)}</span>
                  <button type="button" className={styles.link} style={{ textAlign: "left" }} onClick={() => { setSelectedAlertId(a.alertId); setFocusStudentId(a.studentId); }}>
                    <b>{name}</b> · {formatDateTime(a.confirmedAt)}
                    <br /><span className={cx(styles.muted, styles.small)}>{alertMessage(a)} · 근거 사진 {a.evidence.length}장(학생 기기 보관)</span>
                  </button>
                  {a.acknowledged ? <span className={cx(styles.muted, styles.small)}>✓ 확인됨 {formatDateTime(a.acknowledgedAt)}</span> : (
                    <button type="button" className={cx(styles.btn, styles.btnPrimary, styles.btnSm)} disabled={pending === a.alertId}
                      onClick={() => void ack(a)} aria-label={`${name} 알림 확인 처리`}>확인 처리</button>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </section>
      <StudentEvents studentId={focusStudentId} selectedAlert={selectedAlert}
        onClose={() => { setSelectedAlertId(null); setFocusStudentId(null); }} />
    </div>
  );
}

function StudentEvents({ studentId, selectedAlert, onClose }: {
  studentId: string | null; selectedAlert?: SupervisionAlert; onClose: () => void;
}) {
  const { api, alerts, facilityId, role } = useSupervision();
  const [detail, setDetail] = useState<SupervisionStudentDetail | null>(null);
  const [error, setError] = useState<string | null>(null);
  const key = alerts.filter((a) => a.studentId === studentId).map((a) => `${a.alertId}:${a.acknowledged}`).join(",");
  useEffect(() => {
    let cancelled = false;
    setError(null);
    if (studentId === null) { setDetail(null); return; }
    api.student(studentId).then((d) => { if (!cancelled) setDetail(d); })
      .catch((e: unknown) => { if (!cancelled) setError(e instanceof Error ? e.message : "학생 기록을 불러오지 못했습니다."); });
    return () => { cancelled = true; };
  }, [api, studentId, key]);
  if (studentId === null) return <section className={styles.card}><Placeholder>알림을 누르면 선택한 알림의 근거 사진과 이 학생의 오늘 이상행동 기록이 나타납니다.</Placeholder></section>;
  const currentDetail = detail?.student.studentId === studentId ? detail : null;
  const name = currentDetail?.student.displayName ?? selectedAlert?.studentName ?? studentId;
  const events = currentDetail?.alerts ?? [];
  const selectedEvents = selectedAlert ? [selectedAlert, ...events.filter(event => event.alertId !== selectedAlert.alertId)] : events;
  return (
    <section className={styles.card} aria-labelledby="events-title">
      <div className={styles.cardHead}>
        <h2 id="events-title">{name} 이상행동 기록</h2>
        <span style={{ flex: 1 }} />
        <button type="button" className={styles.closeBtn} aria-label="닫기" onClick={onClose}>✕</button>
      </div>
      {error && <Placeholder error>{error}</Placeholder>}
      {selectedEvents.length === 0 ? !currentDetail && !error ? <Placeholder>불러오는 중…</Placeholder>
        : !error ? <Placeholder>오늘 이상행동 기록이 없습니다.</Placeholder> : null : (
          <div className={styles.alertList}>
            {selectedEvents.map((ev) => (
              <div key={ev.alertId}>
                <p style={{ margin: "8px 0" }}>
                  <b>{ev.behavior ? BEHAVIOR_TEXT[ev.behavior] : alertTitle(ev)}</b> · {formatDateTime(ev.startedAt)} 시작 · {formatDateTime(ev.confirmedAt)} 확정
                  {ev.endedAt ? ` · ${formatDateTime(ev.endedAt)} 종료` : " · 진행 중"}
                </p>
                {ev.evidence.length === 0 ? <p className={cx(styles.muted, styles.small)}>근거 사진 참조 없음</p> : (
                  <ul className={cx(styles.small)} style={{ margin: 0, paddingLeft: 18 }}>
                    {ev.evidence.map((p) => (
                      <li key={p.type + ":" + p.evidenceRef}>{EVIDENCE_TYPE_TEXT[p.type]} · {formatDateTime(p.capturedAt)} · <code>{p.evidenceRef}</code>
                        {role === "facility_admin" && <RemotePhotoButton
                          source={{ kind: "alert", facilityId, studentId, alertId: ev.alertId }} evidenceId={p.evidenceRef} />}
                      </li>
                    ))}
                  </ul>
                )}
              </div>
            ))}
            <p className={cx(styles.muted, styles.small)}>사진 원본은 학생 촬영 단말에 있습니다.</p>
          </div>
        )}
    </section>
  );
}
