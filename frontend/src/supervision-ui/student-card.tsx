import type { SupervisionStudentRow } from "@runners-high/contracts";
import styles from "./supervisor.module.css";
import { cx, LabelBadge } from "./ui";
import { BEHAVIOR_TEXT, FACTOR_TEXT, FACTOR_VALUE_TEXT, formatHm, formatMinutes, formatPercent, labelOf, LABEL_TEXT } from "./view";

/**
 * 학생 상세 카드(대시보드 오른쪽·실시간 모니터링 패널 공용). 사진은 학생 단말에만 있으므로(ADR-0009) 상태 카드로만 보여 주고,
 * 최근 보고의 다섯 관찰 값과 진행 중인 행동 지속 시간을 함께 표시한다.
 */
export function StudentCard({ row, onClose, onReport, onAlerts }: {
  row: SupervisionStudentRow; onClose: () => void; onReport?: () => void; onAlerts: () => void;
}) {
  const label = labelOf(row);
  return (
    <section className={styles.card} aria-labelledby={`student-${row.studentId}`}>
      <div className={styles.cardHead}>
        <div className={styles.detailHeader}>
          <h3 id={`student-${row.studentId}`}>{row.displayName}</h3>
          <LabelBadge label={label} />
        </div>
        <span style={{ flex: 1 }} />
        <button type="button" className={styles.closeBtn} aria-label="닫기" onClick={onClose}>✕</button>
      </div>
      <div className={styles.detailTop}>
        <div className={cx(styles.statusHero, styles[`s-${label}`])} aria-label={`현재 상태 ${LABEL_TEXT[label]}`}>{LABEL_TEXT[label]}</div>
        <table className={styles.facts}>
          <tbody>
            <tr><td>최근 10분 몰입 관찰 비율</td><td>{formatPercent(row.focusRate10m)}</td></tr>
            <tr><td>연속 몰입시간</td><td>{formatMinutes(row.currentStreakSeconds)}</td></tr>
            <tr><td>오늘 측정 시간</td><td>{formatMinutes(row.studySecondsToday)}</td></tr>
            <tr><td>이탈 횟수</td><td>{row.absenceCountToday}회</td></tr>
            <tr><td>마지막 보고</td><td>{formatHm(row.lastReportAt)}</td></tr>
          </tbody>
        </table>
      </div>
      {row.progress.length > 0 && (
        <div className={styles.small} style={{ marginTop: 12 }}>
          <b>진행 중인 행동</b>
          {row.progress.map((p) => (
            <p key={p.behavior} style={{ margin: "4px 0" }}>
              {BEHAVIOR_TEXT[p.behavior]} {formatMinutes(p.durationSeconds)}
              <span className={styles.muted}> · 의심 {p.suspectAfterSeconds === null ? "-" : formatMinutes(p.suspectAfterSeconds)} / 비몰입 {p.nonFocusAfterSeconds === null ? "-" : formatMinutes(p.nonFocusAfterSeconds)} 기준</span>
            </p>
          ))}
        </div>
      )}
      {row.factors && (
        <div className={styles.small} style={{ marginTop: 12 }}>
          <b>최근 AI 관찰</b>
          <p className={styles.muted} style={{ margin: "4px 0" }}>
            {(Object.keys(FACTOR_TEXT) as (keyof typeof FACTOR_TEXT)[]).map((k) => `${FACTOR_TEXT[k]} ${FACTOR_VALUE_TEXT[row.factors![k]]}`).join(" · ")}
          </p>
        </div>
      )}
      <p className={cx(styles.muted, styles.small)}>실시간 판정 기준: 행동 지속 시간(이탈 2·5분, 엎드림·폰 1·3분). AI 추정값이며 자동 제재는 없습니다.</p>
      <div className={styles.actions}>
        <button type="button" className={styles.btn} onClick={onAlerts}>이상행동 기록 보기</button>
        {onReport && <button type="button" className={cx(styles.btn, styles.btnPrimary)} onClick={onReport}>학생 리포트 보기</button>}
      </div>
    </section>
  );
}
