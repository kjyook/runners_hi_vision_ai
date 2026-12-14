import type { FrameStateName, SupervisionAlert, SupervisionBehavior, SupervisionLabel, SupervisionStudentRow } from "@runners-high/contracts";

// 감독관 화면 표시 규칙(SPEC-015 디자인, SPEC-018 데이터). 서버가 계산한 값을 그대로 보여 주고 판정을 다시 하지 않는다.

/** 화면 상태(+ 측정 전) */
export type LabelKey = SupervisionLabel | "NO_DATA";

export const LABEL_TEXT: Record<LabelKey, string> = {
  FOCUSED: "몰입", PRESENT: "재석", LYING_DOWN: "엎드림", PHONE_USAGE: "폰 사용", ABSENCE: "이탈", CHECK_NEEDED: "확인 필요",
  PAUSED: "휴식 중", INACTIVE: "학습 안 함", NO_DATA: "측정 전",
};

/** 카메라 모니터링 필터·인원 카드 순서 */
export const FILTER_LABELS = ["FOCUSED", "PRESENT", "LYING_DOWN", "PHONE_USAGE", "ABSENCE", "CHECK_NEEDED"] as const;
export type FilterKey = "ALL" | (typeof FILTER_LABELS)[number];

export function labelOf(row: Pick<SupervisionStudentRow, "label">): LabelKey {
  return row.label ?? "NO_DATA";
}

export const TIMELINE_TEXT: Record<FrameStateName, string> = {
  FOCUSED: "몰입", LYING_DOWN: "엎드림", PHONE_USAGE: "폰 사용", ABSENCE: "이탈", UNDETERMINED: "의심(판단 불가)",
};

export const BEHAVIOR_TEXT: Record<SupervisionBehavior, string> = { ABSENCE: "자리 이탈", LYING_DOWN: "엎드림", PHONE_USAGE: "폰 사용" };

export const FACTOR_TEXT = {
  person_visible: "사람 보임", phone_interaction: "폰 사용", head_down: "고개 숙임", reading_or_writing: "읽기·쓰기", desk_resting: "엎드림",
} as const;
export const FACTOR_VALUE_TEXT = { yes: "예", no: "아니오", unknown: "모름" } as const;

/** 0~1 → "78%". null 은 "-" */
export function formatPercent(rate: number | null | undefined): string {
  if (rate === null || rate === undefined || !Number.isFinite(rate)) return "-";
  return `${Math.round(rate * 100)}%`;
}

/** 초 → "42분", "6시간 20분", 1분 미만 "1분 미만" */
export function formatMinutes(seconds: number | null | undefined): string {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds) || seconds < 0) return "-";
  if (seconds < 60) return seconds === 0 ? "0분" : "1분 미만";
  const total = Math.floor(seconds / 60);
  const h = Math.floor(total / 60);
  const m = total % 60;
  return h ? (m ? `${h}시간 ${m}분` : `${h}시간`) : `${m}분`;
}

const KST_HM = new Intl.DateTimeFormat("ko-KR", { timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit", hour12: false });
const KST_PARTS = new Intl.DateTimeFormat("ko-KR", { timeZone: "Asia/Seoul", year: "numeric", month: "2-digit", day: "2-digit", weekday: "short" });
const KST_DT = new Intl.DateTimeFormat("ko-KR", { timeZone: "Asia/Seoul", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false });

export function formatHm(iso: string | null | undefined): string {
  if (!iso) return "-";
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? "-" : KST_HM.format(d);
}

export function formatDateTime(iso: string | null | undefined): string {
  if (!iso) return "-";
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? "-" : KST_DT.format(d);
}

export function formatTopDate(d: Date): string {
  const parts = Object.fromEntries(KST_PARTS.formatToParts(d).map((p) => [p.type, p.value]));
  return `${parts.year}. ${parts.month}. ${parts.day}. (${parts.weekday})`;
}

export function formatTopTime(d: Date): string {
  return KST_HM.format(d);
}

export function alertTitle(a: Pick<SupervisionAlert, "kind" | "behavior">): string {
  if (a.kind === "CHECK_NEEDED") return "상태 확인 필요";
  switch (a.behavior) {
    case "ABSENCE": return "자리 이탈";
    case "PHONE_USAGE": return "폰 사용 지속";
    case "LYING_DOWN": return "엎드림 지속";
    default: return "확인 필요";
  }
}

export function alertMessage(a: Pick<SupervisionAlert, "kind" | "behavior">): string {
  if (a.kind === "CHECK_NEEDED") return "카메라 또는 연결 상태를 확인해 주세요.";
  return `${a.behavior ? BEHAVIOR_TEXT[a.behavior] : "비몰입"} 상태가 이어지고 있어요.`;
}

export function countByLabel(rows: readonly SupervisionStudentRow[]): Record<FilterKey, number> {
  const counts: Record<FilterKey, number> = { ALL: rows.length, FOCUSED: 0, PRESENT: 0, LYING_DOWN: 0, PHONE_USAGE: 0, ABSENCE: 0, CHECK_NEEDED: 0 };
  for (const r of rows) {
    const key = labelOf(r);
    if ((FILTER_LABELS as readonly string[]).includes(key)) counts[key as FilterKey] += 1;
  }
  return counts;
}

export function filterRows(rows: readonly SupervisionStudentRow[], filter: FilterKey, query: string): SupervisionStudentRow[] {
  const q = query.replace(/\s+/g, "").toLowerCase();
  return rows.filter((r) => (filter === "ALL" || labelOf(r) === filter)
    && (!q || r.displayName.replace(/\s+/g, "").toLowerCase().includes(q) || r.studentId.toLowerCase().includes(q)));
}

export function pageCount(total: number, pageSize: number): number {
  return Math.max(1, Math.ceil(total / pageSize));
}

export function paginate<T>(items: readonly T[], page: number, pageSize: number): { page: number; items: T[] } {
  const last = pageCount(items.length, pageSize);
  const p = Math.min(Math.max(1, page), last);
  return { page: p, items: items.slice((p - 1) * pageSize, p * pageSize) };
}

/** 알림 병합: 같은 알림은 갱신하되 확인됨을 미확인으로 되돌리지 않는다. 최신순 */
export function mergeAlerts(prev: readonly SupervisionAlert[], incoming: readonly SupervisionAlert[]): SupervisionAlert[] {
  const byId = new Map(prev.map((a) => [a.alertId, a]));
  for (const a of incoming) {
    const old = byId.get(a.alertId);
    byId.set(a.alertId, old?.acknowledged && !a.acknowledged ? old : a);
  }
  return [...byId.values()].sort((x, y) => y.confirmedAt.localeCompare(x.confirmedAt) || y.alertId.localeCompare(x.alertId));
}

/** 이전 목록에 없던 미확인 알림(토스트용) */
export function newOpenAlerts(prev: readonly SupervisionAlert[] | null, next: readonly SupervisionAlert[]): SupervisionAlert[] {
  if (prev === null) return [];
  const seen = new Set(prev.map((a) => a.alertId));
  return next.filter((a) => !a.acknowledged && !seen.has(a.alertId));
}
