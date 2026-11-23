import type { Behavior, CategoryKey, CheckReason, DisplayCategory, EvidenceType, MonitoringStatus, Observation, SessionState } from "@runners-high/contracts";

// 화면 표시 문구. 분류는 비몰입 / 확인 필요 / 몰입 3개다(2026-11-06 결정).
// 확인 필요 = 의심 행동 + 카메라·연결 문제. "비몰입"은 AI 기반 추정이며 학생의 실제 집중력을 진단하지 않는다.

export const CATEGORY_LABEL: Record<DisplayCategory, string> = {
  NON_FOCUSED: "비몰입",
  CHECK_NEEDED: "확인 필요",
  FOCUSED: "몰입",
};

/** 색에만 의존하지 않도록 분류마다 기호를 함께 쓴다 */
export const CATEGORY_ICON: Record<DisplayCategory, string> = {
  NON_FOCUSED: "■",
  CHECK_NEEDED: "▲",
  FOCUSED: "●",
};

export const CATEGORY_HINT: Record<DisplayCategory, string> = {
  NON_FOCUSED: "행동이 기준 시간 이상 지속 · 알림 1회",
  CHECK_NEEDED: "의심 행동이 이어지는 중이거나 카메라·연결 문제",
  FOCUSED: "추적 중인 행동 없음",
};

export const CHECK_REASON_LABEL: Record<CheckReason, string> = {
  SUSPECTED_BEHAVIOR: "의심 행동",
  CAMERA_OR_CONNECTION: "카메라·연결 문제",
};

/** 판정 세부 상태 → 화면 분류(행동별 진행 막대 등 세부 수준 표시용) */
export const STATUS_CATEGORY: Record<MonitoringStatus, DisplayCategory> = {
  NON_FOCUSED: "NON_FOCUSED",
  SUSPECTED: "CHECK_NEEDED",
  CHECK_REQUIRED: "CHECK_NEEDED",
  FOCUSED: "FOCUSED",
};

export const REASON_LABEL: Record<Behavior, string> = {
  ABSENCE: "자리 비움",
  LYING_DOWN: "엎드림",
  PHONE_USAGE: "휴대폰 사용",
  AMBIGUOUS: "고개 숙임·손 미검출",
};

export const SESSION_LABEL: Record<SessionState, string> = {
  NONE: "학습 세션 없음",
  ACTIVE: "학습 중",
  PAUSED: "휴식 중",
  ENDED: "세션 종료",
};

export const EVIDENCE_LABEL: Record<EvidenceType, string> = {
  START: "최초 감지",
  MIDDLE: "지속 중",
  CONFIRMATION: "비몰입 확정",
};

/** AI 분석 카테고리 이름(SPEC-014 v2) */
export const CATEGORY_KEY_LABEL: Record<CategoryKey, string> = {
  presence: "자리에 있음",
  lyingDown: "엎드림",
  phoneUsage: "휴대폰 사용",
  headDown: "고개 숙임",
  handVisible: "손 보임",
};

/** UNKNOWN = 모델이 판단할 수 없다고 답함(그 행동은 판단 보류) */
export const OBSERVATION_LABEL: Record<Observation, string> = {
  YES: "예",
  NO: "아니오",
  UNKNOWN: "판단 불가",
};
