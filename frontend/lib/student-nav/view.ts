import type { BudgetKey, EtaBasis, FocusFrameState, PlanStatus, PlanUnit, RoutineBlockType } from "@runners-high/contracts";

// 학생 화면 표시 규칙(SPEC-016). 서버 값은 비율 0~1·시간 초·시각 UTC 이며, 화면은 서울 시각·%·시간 분으로 보여 준다.
// 데이터 부족(null)은 "-" 로 표시하고 0 으로 바꾸지 않는다.

export const ZONE = "Asia/Seoul";

export const UNIT_TEXT: Record<PlanUnit, string> = {
  PROBLEM: "문제", PAGE: "쪽", WORD: "단어", PASSAGE: "지문", CHAPTER: "단원", LECTURE: "강", MINUTE: "분", ITEM: "개",
};

export const PLAN_STATUS_TEXT: Record<PlanStatus, string> = {
  PLANNED: "예정", IN_PROGRESS: "진행 중", DONE: "완료", SKIPPED: "건너뜀",
};

export const STATE_TEXT: Record<FocusFrameState, string> = {
  FOCUSED: "몰입", LYING_DOWN: "엎드림", PHONE_USAGE: "폰 사용", ABSENCE: "이석", UNDETERMINED: "판단 불가",
};

export const BUDGET_TEXT: Record<BudgetKey, string> = {
  FOCUSED: "몰입", BREAK: "휴식", PHONE_USAGE: "폰 사용", LYING_DOWN: "엎드림", ABSENCE: "이석",
  UNDETERMINED: "판단 불가", MISSING: "측정 없음",
};

export const ETA_BASIS_TEXT: Record<EtaBasis, string> = {
  PLAN: "이 계획 진도 기준", SUBJECT: "같은 과목 기록 기준", INITIAL: "초기 추정(입력한 예상 시간)", NONE: "추정 불가",
};

export const BLOCK_TYPE_TEXT: Record<RoutineBlockType, string> = { STUDY: "학습", BREAK: "휴식", REVIEW: "복습" };

export const WEEKDAY_TEXT = ["월", "화", "수", "목", "금", "토", "일"] as const;

export function formatPercent(rate: number | null | undefined): string {
  if (rate === null || rate === undefined || Number.isNaN(rate)) return "-";
  return `${Math.round(rate * 100)}%`;
}

/** 비율 차이를 %p 로: 0.12 → "+12%p" */
export function formatDeltaPoints(delta: number | null | undefined): string {
  if (delta === null || delta === undefined || Number.isNaN(delta)) return "-";
  const p = Math.round(delta * 100);
  return `${p > 0 ? "+" : ""}${p}%p`;
}

/** 초 → "1시간 20분" / "35분" / "0분" */
export function formatDuration(seconds: number | null | undefined): string {
  if (seconds === null || seconds === undefined) return "-";
  const m = Math.round(seconds / 60);
  if (m < 60) return `${m}분`;
  const h = Math.floor(m / 60);
  const r = m % 60;
  return r === 0 ? `${h}시간` : `${h}시간 ${r}분`;
}

/** 초 → "06:20" (시:분) */
export function formatClock(seconds: number | null | undefined): string {
  if (seconds === null || seconds === undefined) return "-";
  const m = Math.round(seconds / 60);
  return `${String(Math.floor(m / 60)).padStart(2, "0")}:${String(m % 60).padStart(2, "0")}`;
}

/** ISO 시각 → 서울 "HH:mm" */
export function formatHm(iso: string | null | undefined): string {
  if (!iso) return "-";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return "-";
  return new Intl.DateTimeFormat("ko-KR", { timeZone: ZONE, hour: "2-digit", minute: "2-digit", hour12: false }).format(d);
}

/** 서울 기준 오늘 YYYY-MM-DD */
export function todayKst(now: Date = new Date()): string {
  return new Intl.DateTimeFormat("en-CA", { timeZone: ZONE, year: "numeric", month: "2-digit", day: "2-digit" }).format(now);
}

/** "YYYY-MM-DD" 또는 "YYYY-MM" → [년, 월, 일] (없는 칸은 1) */
function ymd(date: string): [number, number, number] {
  const [y = 1970, m = 1, d = 1] = date.split("-").map(Number);
  return [y, m, d];
}

/** YYYY-MM-DD 에 날짜 더하기(달력 계산, 시간대 무관) */
export function addDays(date: string, days: number): string {
  const [y, m, d] = ymd(date);
  const t = new Date(Date.UTC(y, m - 1, d + days));
  return t.toISOString().slice(0, 10);
}

/** 그 날짜가 속한 주의 월요일 */
export function mondayOf(date: string): string {
  const [y, m, d] = ymd(date);
  const dow = new Date(Date.UTC(y, m - 1, d)).getUTCDay(); // 0 = 일
  return addDays(date, dow === 0 ? -6 : 1 - dow);
}

export function monthOf(date: string): string {
  return date.slice(0, 7);
}

export function addMonths(month: string, n: number): string {
  const [y, m] = ymd(month);
  const t = new Date(Date.UTC(y, m - 1 + n, 1));
  return t.toISOString().slice(0, 7);
}

/** "2026-11-22" → "2026. 11. 22. (일)" */
export function formatDateLabel(date: string): string {
  const [y, m, d] = ymd(date);
  const dow = new Date(Date.UTC(y, m - 1, d)).getUTCDay();
  return `${y}. ${String(m).padStart(2, "0")}. ${String(d).padStart(2, "0")}. (${"일월화수목금토"[dow]})`;
}

/** 0~1 비율을 링 차트 길이로 자를 때 쓰는 안전한 값 */
export function clamp01(v: number | null | undefined): number {
  if (v === null || v === undefined || Number.isNaN(v)) return 0;
  return Math.max(0, Math.min(1, v));
}

/** 목표 대비 진도 문구: "12 / 30 문제" */
export function progressText(completed: number, target: number | null, unit: PlanUnit | null): string {
  if (target === null) return completed > 0 ? `${completed}` : "목표 수량 없음";
  return `${completed} / ${target}${unit ? ` ${UNIT_TEXT[unit]}` : ""}`;
}

/** 예상 시간 범위 문구: 범위가 같으면 하나만 */
export function etaText(seconds: number | null, low: number | null, high: number | null): string {
  if (seconds === null) return "추정 불가";
  if (low === null || high === null || Math.round(low / 60) === Math.round(high / 60)) return `약 ${formatDuration(seconds)}`;
  return `약 ${formatDuration(seconds)} (${formatDuration(low)}~${formatDuration(high)})`;
}

/** 시간대별 몰입도 3분류(몰입·의심·비몰입) — 색을 줄이기 위해 5가지 프레임 상태를 묶는다 */
export type FocusGroup = "FOCUS" | "SUSPECT" | "NONFOCUS";

export const FOCUS_GROUP_TEXT: Record<FocusGroup, string> = { FOCUS: "몰입", SUSPECT: "의심(판단 불가)", NONFOCUS: "비몰입" };

/** 몰입 → 몰입, 판단 불가 → 의심, 엎드림·폰 사용·이석 → 비몰입, 측정 없음 → null */
export function focusGroupOf(state: FocusFrameState | null): FocusGroup | null {
  if (state === null) return null;
  if (state === "FOCUSED") return "FOCUS";
  if (state === "UNDETERMINED") return "SUSPECT";
  return "NONFOCUS";
}
