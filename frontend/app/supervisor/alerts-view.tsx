"use client";

import type { SupervisorAlert } from "@runners-high/contracts";
import { useEffect, useState } from "react";
import { formatKstDateTime } from "../../lib/supervisor/format";
import { REASON_LABEL } from "../../lib/supervisor/labels";
import styles from "./supervisor.module.css";
import { cx, Placeholder } from "./ui";

/** 비몰입 진입 알림 목록. 진입 시 1회만 생성되며 확인 처리는 1클릭. 자동 제재 없음. */
export function AlertsView({ alerts, onAcknowledge, onOpenStudent }: {
  alerts: readonly SupervisorAlert[];
  onAcknowledge: (alertId: number) => Promise<void>;
  onOpenStudent: (studentId: number) => void;
}) {
  const [filter, setFilter] = useState<"OPEN" | "ALL">("OPEN");
  const [pending, setPending] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);
  const rows = filter === "OPEN" ? alerts.filter((a) => !a.acknowledged) : alerts;

  async function acknowledge(alertId: number) {
    setPending(alertId);
    setError(null);
    try {
      await onAcknowledge(alertId);
    } catch (e) {
      setError(e instanceof Error ? e.message : "확인 처리에 실패했습니다.");
    } finally {
      setPending(null);
    }
  }

  return (
    <section className={styles.panel} aria-labelledby="alerts-title">
      <div className={styles.panelHead}>
        <h2 id="alerts-title">비몰입 알림</h2>
        <p className={styles.muted}>상태가 비몰입으로 바뀔 때 1회만 생성됩니다.</p>
        <div className={styles.filter} role="group" aria-label="알림 필터">
          {(["OPEN", "ALL"] as const).map((f) => (
            <button key={f} type="button" className={cx(styles.btn, styles.chip, filter === f && styles.chipActive)} aria-pressed={filter === f} onClick={() => setFilter(f)}>
              {f === "OPEN" ? "미확인" : "전체"}
            </button>
          ))}
        </div>
      </div>
      {error && <Placeholder error>{error}</Placeholder>}
      {rows.length === 0 ? (
        <Placeholder>{filter === "OPEN" ? "확인할 알림이 없습니다." : "알림이 없습니다."}</Placeholder>
      ) : (
        <div className={styles.tableWrap}>
        <table className={styles.table}>
          <thead>
            <tr>
              <th scope="col">학생</th>
              <th scope="col">발생 시각</th>
              <th scope="col">사유</th>
              <th scope="col">내용</th>
              <th scope="col">근거</th>
              <th scope="col">상태</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((a) => (
              <tr key={a.alertId}>
                <td>
                  {a.studentName ?? `학생 ${a.studentId}`}
                  {a.seatLabel && <span className={styles.seat}>{a.seatLabel}</span>}
                </td>
                <td>{formatKstDateTime(a.occurredAt)}</td>
                <td><span className={styles.reasonChip}>{REASON_LABEL[a.reason]}</span></td>
                <td>{a.message}</td>
                <td>
                  <button type="button" className={styles.link} onClick={() => onOpenStudent(a.studentId)}>
                    상세·이미지 {a.evidenceImageRefs.length}장
                  </button>
                </td>
                <td>
                  {a.acknowledged ? (
                    <span className={styles.muted}>✓ 확인됨 {formatKstDateTime(a.acknowledgedAt)}</span>
                  ) : (
                    <button
                      type="button"
                      className={cx(styles.btn, styles.btnPrimary, styles.btnSm)}
                      disabled={pending === a.alertId}
                      onClick={() => void acknowledge(a.alertId)}
                      aria-label={`${a.studentName ?? a.studentId} 알림 확인 처리`}
                    >
                      확인 처리
                    </button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        </div>
      )}
    </section>
  );
}

const TOAST_MS = 8000;

export function AlertToasts({ alerts, onDismiss, onOpen }: {
  alerts: readonly SupervisorAlert[];
  onDismiss: (alertId: number) => void;
  onOpen: (alert: SupervisorAlert) => void;
}) {
  return (
    <div className={styles.toasts} aria-live="polite">
      {alerts.map((a) => <Toast key={a.alertId} alert={a} onDismiss={onDismiss} onOpen={onOpen} />)}
    </div>
  );
}

function Toast({ alert, onDismiss, onOpen }: { alert: SupervisorAlert; onDismiss: (id: number) => void; onOpen: (a: SupervisorAlert) => void }) {
  useEffect(() => {
    const timer = setTimeout(() => onDismiss(alert.alertId), TOAST_MS);
    return () => clearTimeout(timer);
  }, [alert.alertId, onDismiss]);
  return (
    <div className={styles.toast} role="status">
      <strong>■ 비몰입</strong> {alert.studentName ?? `학생 ${alert.studentId}`} · {REASON_LABEL[alert.reason]}
      <button type="button" className={styles.toastAction} onClick={() => { onOpen(alert); onDismiss(alert.alertId); }}>보기</button>
      <button type="button" className={styles.toastClose} aria-label="닫기" onClick={() => onDismiss(alert.alertId)}>×</button>
    </div>
  );
}
