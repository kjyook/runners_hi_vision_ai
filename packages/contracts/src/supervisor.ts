// 감독관 모니터링 계약 (SPEC-014). supervisor-api(Spring Boot)의 SupervisorViews·AlertView·RealtimeMessages 와 같은 형태다.
// 시각은 모두 ISO-8601 UTC 문자열이며 화면에서 Asia/Seoul 로 표시한다.

export const MONITORING_STATUSES = ["FOCUSED", "SUSPECTED", "NON_FOCUSED", "CHECK_REQUIRED"] as const;
export const BEHAVIORS = ["ABSENCE", "LYING_DOWN", "PHONE_USAGE", "AMBIGUOUS"] as const;
export const SESSION_STATES = ["NONE", "ACTIVE", "PAUSED", "ENDED"] as const;
export const EVIDENCE_TYPES = ["START", "MIDDLE", "CONFIRMATION"] as const;
/** 화면 3분류(비몰입 / 확인 필요 / 몰입). 확인 필요 = 의심 + 카메라·연결 문제 */
export const DISPLAY_CATEGORIES = ["NON_FOCUSED", "CHECK_NEEDED", "FOCUSED"] as const;
export const CHECK_REASONS = ["SUSPECTED_BEHAVIOR", "CAMERA_OR_CONNECTION"] as const;

export type MonitoringStatus = (typeof MONITORING_STATUSES)[number];
export type Behavior = (typeof BEHAVIORS)[number];
export type SessionState = (typeof SESSION_STATES)[number];
export type EvidenceType = (typeof EVIDENCE_TYPES)[number];
export type DisplayCategory = (typeof DISPLAY_CATEGORIES)[number];
export type CheckReason = (typeof CHECK_REASONS)[number];

/** 학생 현재 상태. 세션이 없으면(sessionState=NONE) status 는 null 이다. */
export interface SupervisorStudentStatus {
  readonly studentId: number;
  readonly name: string;
  readonly seatLabel: string | null;
  readonly sessionId: string | null;
  readonly sessionState: SessionState;
  /** 화면 3분류. 학습 중(ACTIVE)이 아니면 null */
  readonly category: DisplayCategory | null;
  /** 확인 필요의 이유. 그 외 null */
  readonly checkReason: CheckReason | null;
  /** 판정 상태(세부). 화면 분류는 category 를 쓴다 */
  readonly status: MonitoringStatus | null;
  readonly reason: Behavior | null;
  readonly statusChangedAt: string | null;
  readonly reasonStartedAt: string | null;
  /** 대표 사유 행동의 지속 시간(최근 분석 프레임 기준, 초) */
  readonly durationSeconds: number | null;
  readonly lastFrameAt: string | null;
  readonly lastReceivedAt: string | null;
  readonly openAlertId: number | null;
  /** 다른 팀원이 계산하는 비몰입도 점수. 이 서비스는 계산하지 않으며 없으면 null. */
  readonly nonFocusScore: number | null;
}

export interface StudentListResponse {
  readonly serverTime: string;
  readonly institutionId: number;
  readonly students: readonly SupervisorStudentStatus[];
}

export interface BehaviorProgress {
  readonly behavior: Behavior;
  readonly startedAt: string;
  readonly lastSeenAt: string;
  readonly durationSeconds: number;
  readonly suspectAfterSeconds: number | null;
  readonly nonFocusAfterSeconds: number | null;
  readonly level: MonitoringStatus;
  /** 미검출 1장으로 구간을 유지 중 */
  readonly inGrace: boolean;
}

export interface EvidenceImage {
  readonly selectionType: EvidenceType;
  readonly imageRef: string;
  readonly capturedAt: string | null;
  /** 인증 헤더와 함께 요청해야 하는 API 경로(공개 URL 아님) */
  readonly url: string;
}

export interface NonFocusEvent {
  readonly eventId: number;
  readonly reason: Behavior;
  readonly startedAt: string;
  readonly confirmedAt: string;
  readonly endedAt: string | null;
  readonly alertId: number | null;
  readonly acknowledged: boolean;
  readonly images: readonly EvidenceImage[];
}

export interface ThresholdView {
  readonly behavior: Behavior;
  readonly suspectAfterSeconds: number | null;
  readonly nonFocusAfterSeconds: number | null;
}

/** 학생 기기가 올린 최신 카메라 이미지(현재 세션) */
export interface LatestImage {
  readonly imageRef: string;
  readonly capturedAt: string;
  /** 인증 헤더와 함께 요청해야 하는 API 경로 */
  readonly url: string;
}

// ---- AI 분석값: 카테고리 값(YES/NO/UNKNOWN)과 신뢰값(0~1) (SPEC-014 v2) ----

export const CATEGORY_KEYS = ["presence", "lyingDown", "phoneUsage", "headDown", "handVisible"] as const;
export type CategoryKey = (typeof CATEGORY_KEYS)[number];
/** UNKNOWN = AI 모델이 판단할 수 없다고 답한 값(그 행동의 판단을 보류한다) */
export const OBSERVATIONS = ["YES", "NO", "UNKNOWN"] as const;
export type Observation = (typeof OBSERVATIONS)[number];

export interface CategoryObservation {
  readonly value: Observation;
  /** 모델이 보낸 신뢰값(0~1). 보내지 않았으면 null. 판정에는 쓰지 않고 표시만 한다 */
  readonly confidence: number | null;
}

/** 현재 세션의 가장 최근 프레임 AI 분석값. 분석 불가 프레임이면 categories 는 null */
export interface LatestObservation {
  readonly frameId: string;
  readonly capturedAt: string;
  readonly frameStatus: "OK" | "UNAVAILABLE";
  readonly categories: Readonly<Record<CategoryKey, CategoryObservation>> | null;
}

export interface StudentDetailResponse {
  readonly serverTime: string;
  readonly student: SupervisorStudentStatus;
  readonly latestImage: LatestImage | null;
  readonly behaviors: readonly BehaviorProgress[];
  readonly recentEvents: readonly NonFocusEvent[];
  readonly thresholds: readonly ThresholdView[];
  readonly latestObservation: LatestObservation | null;
}

/** 알림 종류(SPEC-015): 비몰입 지속 | 카메라·연결 상태 확인 필요 */
export const ALERT_TYPES = ["NON_FOCUSED", "CHECK_NEEDED"] as const;
export type AlertType = (typeof ALERT_TYPES)[number];

export interface SupervisorAlert {
  readonly alertId: number;
  readonly eventId: number;
  /** 실시간 메시지의 type(ALERT_RAISED 등)과 겹치지 않게 alertType 으로 둔다 */
  readonly alertType: AlertType;
  readonly studentId: number;
  readonly studentName: string | null;
  readonly seatLabel: string | null;
  readonly sessionId: string;
  /** 비몰입 사유. 상태 확인 필요(CHECK_NEEDED) 알림은 null */
  readonly reason: Behavior | null;
  readonly message: string;
  readonly occurredAt: string;
  readonly evidenceImageRefs: readonly string[];
  readonly acknowledged: boolean;
  readonly acknowledgedAt: string | null;
}

export interface SupervisorMe {
  readonly supervisorId: number;
  readonly supervisorName: string | null;
  readonly institutionId: number;
  readonly institutionName: string | null;
  /** 데이터 출처(SPEC-015): 로컬·테스트 시드면 화면에 "로컬 테스트 데이터" 를 표시한다 */
  readonly dataSource?: "LOCAL_TEST" | "SHARED";
}

export interface ApiError {
  readonly code: string;
  readonly message: string;
}

// ---- 실시간(STOMP) 메시지 ----

export type StudentStatusMessage = SupervisorStudentStatus & {
  readonly type: "STUDENT_STATUS";
  readonly eventId: string;
  readonly occurredAt: string;
};

export type AlertMessage = SupervisorAlert & {
  readonly type: "ALERT_RAISED" | "ALERT_ACKNOWLEDGED";
  readonly messageId: string;
};

export const supervisorTopics = {
  students: (institutionId: number) => `/topic/institutions/${institutionId}/students`,
  alerts: (institutionId: number) => `/topic/institutions/${institutionId}/alerts`,
} as const;

// ---- 경계 검증 ----

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function isOneOf<T extends string>(values: readonly T[], value: unknown): value is T {
  return typeof value === "string" && (values as readonly string[]).includes(value);
}

function isNullableString(value: unknown): boolean {
  return value === null || value === undefined || typeof value === "string";
}

export function isStudentStatus(value: unknown): value is SupervisorStudentStatus {
  return (
    isRecord(value) &&
    typeof value.studentId === "number" &&
    typeof value.name === "string" &&
    isOneOf(SESSION_STATES, value.sessionState) &&
    (value.category === null || value.category === undefined || isOneOf(DISPLAY_CATEGORIES, value.category)) &&
    (value.status === null || isOneOf(MONITORING_STATUSES, value.status)) &&
    (value.reason === null || value.reason === undefined || isOneOf(BEHAVIORS, value.reason)) &&
    isNullableString(value.statusChangedAt) &&
    isNullableString(value.lastFrameAt) &&
    (value.nonFocusScore === null || value.nonFocusScore === undefined || typeof value.nonFocusScore === "number")
  );
}

export function isStudentStatusMessage(value: unknown): value is StudentStatusMessage {
  return isRecord(value) && value.type === "STUDENT_STATUS" && isStudentStatus(value);
}

export function isSupervisorAlert(value: unknown): value is SupervisorAlert {
  return (
    isRecord(value) &&
    typeof value.alertId === "number" &&
    typeof value.eventId === "number" &&
    typeof value.studentId === "number" &&
    isOneOf(ALERT_TYPES, value.alertType) &&
    (value.reason === null || isOneOf(BEHAVIORS, value.reason)) &&
    typeof value.message === "string" &&
    typeof value.occurredAt === "string" &&
    typeof value.acknowledged === "boolean" &&
    Array.isArray(value.evidenceImageRefs)
  );
}

export function isAlertMessage(value: unknown): value is AlertMessage {
  return isRecord(value) && (value.type === "ALERT_RAISED" || value.type === "ALERT_ACKNOWLEDGED") && isSupervisorAlert(value);
}

// ---- 학생 기기(카메라 캡처) → supervisor-api ----

export interface VisionCategories {
  readonly presence: boolean;
  readonly lyingDown: boolean;
  readonly phoneUsage: boolean;
  readonly headDown: boolean;
  readonly handVisible: boolean;
}

/** 요청의 카테고리 값: true / false / "unknown"(판단 불가) */
export type CategoryValue = boolean | "unknown";
/** 값 + 신뢰값(0~1, 생략 가능) */
export interface CategoryReading {
  readonly value: CategoryValue;
  readonly confidence?: number | null;
}
export type CategoryInput = CategoryValue | CategoryReading;
/** 분석기가 보내는 5개 카테고리. VisionCategories(모두 true/false)도 이 형태에 들어간다 */
export type VisionCategoryReadings = Readonly<Record<CategoryKey, CategoryInput>>;

/** POST /api/vision/frames 의 metadata 파트(또는 POST /api/vision/results 본문) */
export interface VisionFrameMetadata {
  readonly studentId: number;
  readonly sessionId: string;
  readonly frameId: string;
  /** 캡처 시각(ISO-8601, 오프셋 포함) */
  readonly capturedAt: string;
  readonly frameStatus?: "OK" | "UNAVAILABLE";
  readonly categories?: VisionCategoryReadings;
  readonly imageRef?: string;
}

export interface VisionIngestResponse {
  readonly frameId: string;
  readonly result: "ACCEPTED" | "DUPLICATE";
  readonly imageRef: string | null;
  readonly imageStored: boolean;
}

export const FRAME_OUTCOMES = ["PENDING", "APPLIED", "IGNORED_OUT_OF_ORDER", "IGNORED_SESSION_PAUSED", "IGNORED_SESSION_ENDED", "REJECTED_SESSION_MISMATCH", "FAILED_INVALID_DATA", "FAILED_RETRY_EXHAUSTED", "FAILED"] as const;
export type FrameOutcome = (typeof FRAME_OUTCOMES)[number];

export interface VisionFrameStatus {
  readonly frameId: string;
  readonly outcome: FrameOutcome;
  readonly capturedAt: string;
  readonly receivedAt: string;
  readonly processedAt: string | null;
  readonly imageRef: string | null;
  readonly currentStatus: MonitoringStatus | null;
}

/** GET·PATCH /api/vision/sessions/{sessionId}. change 는 PATCH 응답에만 있다(GET 은 null). */
export interface VisionSessionStatus {
  readonly sessionId: string;
  readonly state: Exclude<SessionState, "NONE">;
  readonly stateChangedAt: string | null;
  readonly change: "APPLIED" | "UNCHANGED" | "IN_PROGRESS" | null;
}

export interface VisionMe {
  readonly principalType: "STUDENT" | "INGEST_SERVICE" | "SUPERVISOR";
  readonly institutionId: number;
  readonly studentId: number | null;
  readonly studentName: string | null;
  readonly seatLabel: string | null;
}

// ---- 감독관 화면 개편(SPEC-015): 반·몰입률 집계 ----
// 몰입률은 0~1 비율이며 데이터가 부족하면 null 이다(결측을 0% 로 표시하지 않는다).

/** 화면 상태 라벨. INACTIVE = 세션 없음·휴식, null = 측정 전 */
export const STUDENT_LABELS = ["FOCUSED", "LYING_DOWN", "PHONE_USAGE", "ABSENCE", "CHECK_NEEDED", "INACTIVE"] as const;
export type StudentLabel = (typeof STUDENT_LABELS)[number];
/** 1분 타임라인 칸 상태. null = 결측 */
export type TimelineState = "FOCUSED" | "LYING_DOWN" | "PHONE_USAGE" | "ABSENCE" | "UNDETERMINED";

export interface ClassroomSummary {
  readonly classroomId: number;
  readonly name: string;
  readonly studentCount: number;
  readonly activeCount: number;
  readonly focusRate10m: number | null;
}

export interface OverviewSummary {
  readonly activeStudents: number;
  readonly totalStudents: number;
  readonly focusRate10m: number | null;
  readonly attentionCount: number;
  readonly avgCurrentStreakSeconds: number | null;
}

export interface ClassroomStudentRow {
  readonly studentId: number;
  readonly name: string;
  readonly seatLabel: string | null;
  readonly sessionState: SessionState;
  readonly label: StudentLabel | null;
  /** 주의 학생(학습 중이고 판정이 의심·비몰입·카메라 문제) — 목록 상단 정렬 */
  readonly attention: boolean;
  readonly status: MonitoringStatus | null;
  readonly reason: Behavior | null;
  readonly focusRate10m: number | null;
  readonly lastFrameAt: string | null;
  readonly currentStreakSeconds: number;
  readonly studyTodaySeconds: number;
  readonly absenceCountToday: number;
  readonly openAlertId: number | null;
}

export interface TrendPoint {
  readonly hour: number;
  readonly focusRate: number | null;
}

export interface ClassroomOverview {
  readonly serverTime: string;
  readonly classroom: ClassroomSummary;
  readonly summary: OverviewSummary;
  readonly comparison: readonly ClassroomSummary[];
  readonly students: readonly ClassroomStudentRow[];
  readonly hourlyTrend: readonly TrendPoint[];
}

export interface TimelineCell {
  readonly start: string;
  readonly state: TimelineState | null;
}

export interface StudentReport {
  readonly serverTime: string;
  readonly studentId: number;
  readonly name: string;
  readonly minutes: number;
  readonly focusRate: number | null;
  readonly focusedSeconds: number;
  readonly longestStreakSeconds: number;
  readonly absenceCount: number;
  readonly timeline: readonly TimelineCell[];
}
