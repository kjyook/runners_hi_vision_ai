import type { ClassroomStudentRow, StudentLabel, SupervisorAlert, TimelineState } from "@runners-high/contracts";

// 감독관 화면 개편(SPEC-015) 표시 규칙. 서버가 계산한 값을 그대로 보여 주고 판정을 다시 계산하지 않는다.

/** 화면 상태(5종 + 세션 없음·측정 전) */
export type LabelKey = StudentLabel | "NO_DATA";

export const LABEL_TEXT: Record<LabelKey, string> = {
  FOCUSED: "몰입",
  LYING_DOWN: "엎드림",
  PHONE_USAGE: "폰 사용",
  ABSENCE: "이탈",
  CHECK_NEEDED: "확인 필요",
  INACTIVE: "학습 안 함",
  NO_DATA: "측정 전",
};

/** 카메라 모니터링 필터·인원 카드 순서 */
export const FILTER_LABELS = ["FOCUSED", "LYING_DOWN", "PHONE_USAGE", "ABSENCE", "CHECK_NEEDED"] as const;
export type FilterKey = "ALL" | (typeof FILTER_LABELS)[number];

export function labelOf(row: Pick<ClassroomStudentRow, "label">): LabelKey {
  return row.label ?? "NO_DATA";
}

export const TIMELINE_TEXT: Record<TimelineState, string> = {
  FOCUSED: "몰입",
  LYING_DOWN: "엎드림",
  PHONE_USAGE: "폰 사용",
  ABSENCE: "이탈",
  UNDETERMINED: "판단 불가",
};

/** 0~1 비율 → "78%". 데이터 부족(null)은 "-" (0% 로 표시하지 않는다) */
export function formatPercent(rate: number | null | undefined): string {
  if (rate === null || rate === undefined || !Number.isFinite(rate)) return "-";
  return `${Math.round(rate * 100)}%`;
}

/** 초 → "42분", "6시간 20분", 1분 미만은 "1분 미만", null 은 "-" */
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

/** ISO → "14:31" (Asia/Seoul) */
export function formatHm(iso: string | null | undefined): string {
  if (!iso) return "-";
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? "-" : KST_HM.format(d);
}

/** 상단바 날짜: "2026. 11. 22. (일)" */
export function formatTopDate(d: Date): string {
  const parts = Object.fromEntries(KST_PARTS.formatToParts(d).map((p) => [p.type, p.value]));
  return `${parts.year}. ${parts.month}. ${parts.day}. (${parts.weekday})`;
}

export function formatTopTime(d: Date): string {
  return KST_HM.format(d);
}

/** 알림 제목 */
export function alertTitle(a: Pick<SupervisorAlert, "alertType" | "reason">): string {
  if (a.alertType === "CHECK_NEEDED") return "상태 확인 필요";
  switch (a.reason) {
    case "ABSENCE": return "자리 이탈";
    case "PHONE_USAGE": return "폰 사용 지속";
    case "LYING_DOWN": return "엎드림 지속";
    case "AMBIGUOUS": return "자세 확인 필요";
    default: return "확인 필요";
  }
}

/** 상태별 인원(카메라 모니터링 상단 카드) */
export function countByLabel(rows: readonly ClassroomStudentRow[]): Record<FilterKey, number> {
  const counts = { ALL: rows.length, FOCUSED: 0, LYING_DOWN: 0, PHONE_USAGE: 0, ABSENCE: 0, CHECK_NEEDED: 0 } as Record<FilterKey, number>;
  for (const r of rows) {
    const key = labelOf(r);
    if ((FILTER_LABELS as readonly string[]).includes(key)) counts[key as FilterKey] += 1;
  }
  return counts;
}

/** 상태 필터 + 이름 검색(공백 무시, 대소문자 무시). 서버 정렬(주의 학생 우선)을 유지한다 */
export function filterRows(rows: readonly ClassroomStudentRow[], filter: FilterKey, query: string): ClassroomStudentRow[] {
  const q = query.replace(/\s+/g, "").toLowerCase();
  return rows.filter((r) =>
    (filter === "ALL" || labelOf(r) === filter) &&
    (!q || r.name.replace(/\s+/g, "").toLowerCase().includes(q) || (r.seatLabel ?? "").toLowerCase().includes(q)));
}

export function pageCount(total: number, pageSize: number): number {
  return Math.max(1, Math.ceil(total / pageSize));
}

/** 1부터 시작하는 페이지. 범위를 벗어나면 마지막 페이지로 맞춘다 */
export function paginate<T>(items: readonly T[], page: number, pageSize: number): { page: number; items: T[] } {
  const last = pageCount(items.length, pageSize);
  const p = Math.min(Math.max(1, page), last);
  return { page: p, items: items.slice((p - 1) * pageSize, p * pageSize) };
}

/** 카메라 그리드에 사진을 보여 줄지(SPEC-015 Q-02): 주의 학생이고 최근 2분 안의 저장 이미지가 있을 때만 */
export const PHOTO_MAX_AGE_MS = 2 * 60_000;
export function showPhoto(row: Pick<ClassroomStudentRow, "attention">, imageCapturedAt: string | null | undefined, now: number): boolean {
  if (!row.attention || !imageCapturedAt) return false;
  const t = new Date(imageCapturedAt).getTime();
  return Number.isFinite(t) && now - t <= PHOTO_MAX_AGE_MS && now - t >= -60_000;
}
