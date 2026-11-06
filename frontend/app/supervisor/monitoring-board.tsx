"use client";

import type { StudentStatus } from "@runners-high/contracts";
import { formatDuration, formatKstTime, formatScore } from "../../lib/supervisor/format";
import { CATEGORY_HINT, CHECK_REASON_LABEL, REASON_LABEL, SESSION_LABEL } from "../../lib/supervisor/labels";
import { countGroups, groupKey, groupStudents, type BoardGroupKey, type StudentTable } from "../../lib/supervisor/store";
import styles from "./supervisor.module.css";
import { cx, GROUP_ICON, GROUP_LABEL, StatusBadge } from "./ui";

export type BoardFilter = BoardGroupKey | "ALL";

const SUMMARY_KEYS = ["NON_FOCUSED", "CHECK_NEEDED", "FOCUSED"] as const;

/** 상단 요약 + 필터: 전체 · 비몰입 · 확인 필요 · 몰입 (세션 없음은 분류가 아니므로 목록 맨 아래에만 표시) */
export function StatusSummary({ table, filter, onFilter }: { table: StudentTable; filter: BoardFilter; onFilter: (f: BoardFilter) => void }) {
  const counts = countGroups(table);
  return (
    <div className={styles.summary} role="group" aria-label="분류 필터">
      <button type="button" className={cx(styles.summaryItem, filter === "ALL" && styles.summaryActive)} aria-pressed={filter === "ALL"} onClick={() => onFilter("ALL")}>
        <span className={styles.summaryLabel}>전체</span>
        <span className={styles.summaryCount}>{table.size}명</span>
      </button>
      {SUMMARY_KEYS.map((key) => (
        <button
          key={key}
          type="button"
          className={cx(styles.summaryItem, styles[`summary-${key}`], filter === key && styles.summaryActive)}
          aria-pressed={filter === key}
          onClick={() => onFilter(key)}
        >
          <span className={styles.summaryLabel}>
            <span aria-hidden="true">{GROUP_ICON[key]}</span> {GROUP_LABEL[key]}
          </span>
          <span className={styles.summaryCount}>{counts[key]}명</span>
        </button>
      ))}
    </div>
  );
}

/** 분류별 묶음(비몰입이 맨 위). 묶음 안은 순위·점수 정렬 없이 좌석 순 */
export function StudentBoard({ table, filter, selectedId, openAlertStudents, onSelect }: {
  table: StudentTable;
  filter: BoardFilter;
  selectedId: number | null;
  /** 미확인 알림이 있는 학생(알림 목록 기준 — 확인 처리 즉시 반영) */
  openAlertStudents: ReadonlySet<number>;
  onSelect: (studentId: number) => void;
}) {
  const groups = groupStudents(table).filter((g) => filter === "ALL" || g.key === filter);
  return (
    <div className={styles.board}>
      {groups.map((group) => {
        if (group.key === "INACTIVE" && group.students.length === 0) return null;
        return (
          <section key={group.key} className={cx(styles.group, styles[`group-${group.key}`])} aria-label={`${GROUP_LABEL[group.key]} ${group.students.length}명`}>
            <h3 className={styles.groupTitle}>
              <StatusBadge status={group.key} /> <span className={styles.muted}>{group.students.length}명</span>
              <span className={styles.groupHint}>{group.key === "INACTIVE" ? "분류하지 않음 · 판정하지 않음" : CATEGORY_HINT[group.key]}</span>
            </h3>
            {group.students.length === 0 ? (
              <p className={styles.groupEmpty}>해당 학생 없음</p>
            ) : (
              <div className={styles.cards}>
                {group.students.map((s) => (
                  <StudentCard
                    key={s.studentId}
                    student={s}
                    selected={selectedId === s.studentId}
                    hasOpenAlert={openAlertStudents.has(s.studentId)}
                    onSelect={onSelect}
                  />
                ))}
              </div>
            )}
          </section>
        );
      })}
    </div>
  );
}

/** 카드의 사유 줄: 비몰입·의심이면 행동과 지속 시간, 카메라·연결 문제면 그 사실 */
function reasonLine(s: StudentStatus): string | null {
  if (s.category === "NON_FOCUSED" && s.reason) return `${REASON_LABEL[s.reason]} · ${formatDuration(s.durationSeconds)}`;
  if (s.category === "CHECK_NEEDED") {
    if (s.checkReason === "SUSPECTED_BEHAVIOR" && s.reason) {
      return `${CHECK_REASON_LABEL.SUSPECTED_BEHAVIOR} · ${REASON_LABEL[s.reason]} ${formatDuration(s.durationSeconds)}`;
    }
    if (s.checkReason) return CHECK_REASON_LABEL[s.checkReason];
  }
  return null;
}

function StudentCard({ student, selected, hasOpenAlert, onSelect }: {
  student: StudentStatus;
  selected: boolean;
  hasOpenAlert: boolean;
  onSelect: (id: number) => void;
}) {
  const key = groupKey(student);
  const reason = reasonLine(student);
  return (
    <button
      type="button"
      className={cx(styles.card, styles[`card-${key}`], selected && styles.cardSelected)}
      onClick={() => onSelect(student.studentId)}
      aria-pressed={selected}
    >
      <span className={styles.cardTop}>
        <span className={styles.cardName}>
          {student.name}
          {student.seatLabel && <span className={styles.seat}>{student.seatLabel}</span>}
        </span>
        <StatusBadge status={key} size="sm" />
      </span>
      {reason && <span className={cx(styles.cardReason, key === "CHECK_NEEDED" && styles.cardReasonCheck)}>{reason}</span>}
      <span className={styles.cardMeta}>
        {key === "INACTIVE"
          ? SESSION_LABEL[student.sessionState]
          : student.statusChangedAt
            ? `${formatKstTime(student.statusChangedAt)}부터`
            : "분석 대기"}
      </span>
      <span className={styles.cardBadges}>
        {hasOpenAlert && <span className={cx(styles.tagBadge, styles.tagAlert)}>미확인 알림</span>}
        <span className={styles.tagBadge}>점수 {formatScore(student.nonFocusScore)}</span>
      </span>
    </button>
  );
}
