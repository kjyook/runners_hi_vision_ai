import type { SupervisionStudentRow } from "@runners-high/contracts";
import styles from "./supervisor.module.css";
import { cx, LabelBadge } from "./ui";
import type { LiveStudentPhoto } from "./live-photo";
import { BEHAVIOR_TEXT, FACTOR_TEXT, FACTOR_VALUE_TEXT, formatHm, formatMinutes, formatPercent, labelOf } from "./view";

/** 학생 상세 카드(대시보드·실시간 모니터링 공용). */
export function StudentCard({ row, photo, onClose, onReport, onAlerts }: {
  row: SupervisionStudentRow; photo?: LiveStudentPhoto; onClose: () => void; onReport?: () => void; onAlerts: () => void;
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
        {photo && <div className={styles.livePhoto} aria-label="최근 촬영 사진">
          {photo.image && <>
            <img src={photo.image.url} alt="학생 단말에서 가져온 최근 사진" />
            <time dateTime={photo.image.capturedAt}>촬영 {new Date(photo.image.capturedAt).toLocaleTimeString("ko-KR", { timeZone: "Asia/Seoul", hour12: false })}</time>
          </>}
          {photo.pending && !photo.image && <p role="status">사진을 불러오는 중…</p>}
          {photo.issue && <p role="status">{photo.issue}</p>}
          <button type="button" className={cx(styles.btn, styles.btnGhost)} disabled={photo.pending} onClick={photo.request}>사진 요청</button>
        </div>}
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
