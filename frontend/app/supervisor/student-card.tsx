"use client";

import type { ClassroomStudentRow, StudentDetailResponse } from "@runners-high/contracts";
import { useEffect, useState } from "react";
import { formatHm, formatMinutes, formatPercent, labelOf, LABEL_TEXT, showPhoto } from "../../lib/supervisor/view";
import { AuthImage } from "./evidence-image";
import { useSupervisor } from "./supervisor-shell";
import styles from "./supervisor.module.css";
import { cx, LabelBadge } from "./ui";

/**
 * 학생 상세 카드(대시보드 오른쪽 카드·카메라 모니터링 패널 공용, SPEC-015).
 * 사진은 주의 학생이고 최근 2분 안에 저장된 이미지가 있을 때만 권한 확인 API 로 보여 주고, 그 외에는 상태 카드로 표시한다.
 */
export function StudentCard({ row, onClose, onReport, onAlerts }: {
  row: ClassroomStudentRow;
  onClose: () => void;
  onReport?: () => void;
  onAlerts: () => void;
}) {
  const { api, now } = useSupervisor();
  const [detail, setDetail] = useState<StudentDetailResponse | null>(null);
  const label = labelOf(row);

  useEffect(() => {
    let cancelled = false;
    setDetail(null);
    if (!row.attention) return; // 사진은 주의 학생만 본다
    api.student(row.studentId).then((d) => { if (!cancelled) setDetail(d); }).catch(() => undefined);
    return () => { cancelled = true; };
  }, [api, row.studentId, row.attention, row.lastFrameAt]);

  const image = detail?.latestImage ?? null;
  const photo = image && showPhoto(row, image.capturedAt, now.getTime()) ? image : null;

  return (
    <section className={styles.card} aria-labelledby={`student-${row.studentId}`}>
      <div className={styles.cardHead}>
        <div className={styles.detailHeader}>
          <h3 id={`student-${row.studentId}`}>{row.name}</h3>
          <LabelBadge label={label} />
        </div>
        <span className={styles.spacer} style={{ flex: 1 }} />
        <button type="button" className={styles.closeBtn} aria-label="닫기" onClick={onClose}>✕</button>
      </div>
      <div className={styles.detailTop}>
        {photo ? (
          <AuthImage api={api} url={photo.url} alt={`${row.name} 최근 저장 이미지`} caption={`${formatHm(photo.capturedAt)} 캡처`} />
        ) : (
          <div className={cx(styles.statusHero, styles[`s-${label}`])} aria-label={`현재 상태 ${LABEL_TEXT[label]}`}>
            {LABEL_TEXT[label]}
          </div>
        )}
        <table className={styles.facts}>
          <tbody>
            <tr><td>최근 10분 몰입률</td><td>{formatPercent(row.focusRate10m)}</td></tr>
            <tr><td>연속 몰입시간</td><td>{formatMinutes(row.currentStreakSeconds)}</td></tr>
            <tr><td>오늘 공부시간</td><td>{formatMinutes(row.studyTodaySeconds)}</td></tr>
            <tr><td>이탈 횟수</td><td>{row.absenceCountToday}회</td></tr>
            <tr><td>마지막 측정</td><td>{formatHm(row.lastFrameAt)}</td></tr>
          </tbody>
        </table>
      </div>
      <div className={styles.actions}>
        <button type="button" className={styles.btn} onClick={onAlerts}>이상행동 기록 보기</button>
        {onReport && <button type="button" className={cx(styles.btn, styles.btnPrimary)} onClick={onReport}>학생 리포트 보기</button>}
      </div>
    </section>
  );
}
