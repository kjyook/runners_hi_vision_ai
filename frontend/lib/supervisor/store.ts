import type { AlertMessage, DisplayCategory, SupervisorStudentStatus, StudentStatusMessage, SupervisorAlert } from "@runners-high/contracts";

// 대시보드 상태 동기화(순수 함수). 규칙은 서버가 판정하며 화면은 받은 값을 병합만 한다.
// 원칙: HTTP 스냅샷이 기준이고, WebSocket 메시지는 그 이후의 변경만 덮어쓴다.

/** 3분류 + 분류하지 않는 학생(세션 없음·휴식·종료) */
export type BoardGroupKey = DisplayCategory | "INACTIVE";

/** 현황판 묶음 순서: 확인이 급한 순. INACTIVE 는 분류가 아니라 맨 아래 목록이다. */
export const GROUP_ORDER: readonly BoardGroupKey[] = ["NON_FOCUSED", "CHECK_NEEDED", "FOCUSED", "INACTIVE"];

export interface StudentEntry {
  readonly student: SupervisorStudentStatus;
  /** 이 항목을 만든 데이터의 시각(스냅샷 serverTime 또는 메시지 occurredAt, ms) */
  readonly asOf: number;
}

export type StudentTable = ReadonlyMap<number, StudentEntry>;

function toMs(iso: string | null | undefined): number {
  if (!iso) return 0;
  const t = new Date(iso).getTime();
  return Number.isNaN(t) ? 0 : t;
}

/** HTTP 스냅샷 적용. 스냅샷 이후에 도착한 메시지(asOf 가 더 늦음)는 유지한다. */
export function applySnapshot(prev: StudentTable, students: readonly SupervisorStudentStatus[], serverTime: string): StudentTable {
  const asOf = toMs(serverTime);
  const next = new Map<number, StudentEntry>();
  for (const s of students) {
    const old = prev.get(s.studentId);
    next.set(s.studentId, old && old.asOf > asOf ? old : { student: s, asOf });
  }
  return next;
}

/** WebSocket 상태 메시지 적용. 모르는 학생(타 기관·목록 밖)이나 오래된 메시지는 무시한다. */
export function applyStatusMessage(prev: StudentTable, msg: StudentStatusMessage): StudentTable {
  const old = prev.get(msg.studentId);
  if (!old) return prev;
  const asOf = toMs(msg.occurredAt);
  if (asOf < old.asOf) return prev;
  const { type: _type, eventId: _eventId, occurredAt: _occurredAt, ...student } = msg;
  void _type;
  void _eventId;
  void _occurredAt;
  const next = new Map(prev);
  next.set(msg.studentId, { student: { ...old.student, ...student }, asOf });
  return next;
}

/** 분류는 서버가 준 category 를 그대로 쓴다(화면에서 다시 판정하지 않음) */
export function groupKey(s: SupervisorStudentStatus): BoardGroupKey {
  if (s.sessionState !== "ACTIVE" || !s.category) return "INACTIVE";
  return s.category;
}

/** 상태별 묶음. 묶음 안은 순위 없이 좌석/학생 번호 순 */
export function groupStudents(table: StudentTable): { key: BoardGroupKey; students: SupervisorStudentStatus[] }[] {
  const buckets = new Map<BoardGroupKey, SupervisorStudentStatus[]>(GROUP_ORDER.map((k) => [k, []]));
  for (const { student } of table.values()) buckets.get(groupKey(student))?.push(student);
  for (const list of buckets.values()) {
    list.sort((a, b) => (a.seatLabel ?? "").localeCompare(b.seatLabel ?? "") || a.studentId - b.studentId);
  }
  return GROUP_ORDER.map((key) => ({ key, students: buckets.get(key) ?? [] }));
}

export function countGroups(table: StudentTable): Record<BoardGroupKey, number> {
  const counts = Object.fromEntries(GROUP_ORDER.map((k) => [k, 0])) as Record<BoardGroupKey, number>;
  for (const { student } of table.values()) counts[groupKey(student)] += 1;
  return counts;
}

/** 알림 목록 병합: 신규는 앞에, 같은 알림은 갱신(확인 처리). 최신순 유지 */
export function mergeAlerts(prev: readonly SupervisorAlert[], incoming: readonly SupervisorAlert[]): SupervisorAlert[] {
  const byId = new Map<number, SupervisorAlert>(prev.map((a) => [a.alertId, a]));
  for (const a of incoming) {
    const old = byId.get(a.alertId);
    // 확인 처리된 상태를 미확인으로 되돌리지 않는다(순서가 뒤바뀐 메시지 대비)
    byId.set(a.alertId, old?.acknowledged && !a.acknowledged ? old : a);
  }
  return [...byId.values()].sort((x, y) => toMs(y.occurredAt) - toMs(x.occurredAt) || y.alertId - x.alertId);
}

export function applyAlertMessage(prev: readonly SupervisorAlert[], msg: AlertMessage): { alerts: SupervisorAlert[]; isNew: boolean } {
  const isNew = msg.type === "ALERT_RAISED" && !prev.some((a) => a.alertId === msg.alertId);
  const { type: _type, messageId: _messageId, ...alert } = msg;
  void _type;
  void _messageId;
  return { alerts: mergeAlerts(prev, [alert]), isNew };
}

export function openAlertCount(alerts: readonly SupervisorAlert[]): number {
  return alerts.filter((a) => !a.acknowledged).length;
}
