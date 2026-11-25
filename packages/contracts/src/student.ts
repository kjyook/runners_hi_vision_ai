// 학생 학습 내비게이션 API 계약(SPEC-017). 서버 원본: supervisor-api `learning/LearningViews.java`·`ReportViews.java`.
// 비율은 0~1, 시간은 초, 시각은 ISO-8601(UTC), 학습일(date)은 서울 기준 YYYY-MM-DD. 데이터 부족 값은 null.

export const PLAN_STATUSES = ["PLANNED", "IN_PROGRESS", "DONE", "SKIPPED"] as const;
export type PlanStatus = (typeof PLAN_STATUSES)[number];

/** 목표 단위: 문제·쪽·단어·지문·단원·강·분·개 */
export const PLAN_UNITS = ["PROBLEM", "PAGE", "WORD", "PASSAGE", "CHAPTER", "LECTURE", "MINUTE", "ITEM"] as const;
export type PlanUnit = (typeof PLAN_UNITS)[number];

export const SESSION_TYPES = ["SELF_STUDY", "CLASS"] as const;
export type SessionType = (typeof SESSION_TYPES)[number];

export type SessionEndReason = "USER" | "REPLACED";
export type BreakSource = "MANUAL" | "SUGGESTED";

/** 프레임 상태(감독관 집계와 같은 해석) */
export type FocusFrameState = "FOCUSED" | "LYING_DOWN" | "PHONE_USAGE" | "ABSENCE" | "UNDETERMINED";

export interface StudentMe {
  readonly studentId: string;
  readonly name: string;
  readonly facilityId: string;
  readonly facilityName: string | null;
  readonly timezone: string;
}

export interface SubjectView {
  readonly subjectId: string;
  readonly name: string;
}

export interface PlanCreateRequest {
  readonly title: string;
  readonly subjectId?: string | null;
  readonly planDate: string;
  readonly targetAmount?: number | null;
  readonly unit?: PlanUnit | null;
  readonly difficulty?: number | null;
  readonly expectedMinutes?: number | null;
}

/** 보내지 않거나 null 인 필드는 바뀌지 않는다 */
export interface PlanUpdateRequest extends Partial<PlanCreateRequest> {
  readonly status?: PlanStatus | null;
}

export interface StudyPlanView {
  readonly planId: string;
  readonly subjectId: string | null;
  readonly subjectName: string | null;
  readonly title: string;
  readonly planDate: string;
  readonly targetAmount: number | null;
  readonly unit: PlanUnit | null;
  readonly difficulty: number | null;
  readonly expectedMinutes: number | null;
  readonly status: PlanStatus;
  /** 누적 완료 수량(진도 기록 최신값, 없으면 0) */
  readonly completedAmount: number;
  readonly remainingAmount: number | null;
  readonly completedAt: string | null;
  readonly updatedAt: string;
}

export interface ProgressRequest {
  /** 누적 완료 수량. 이전 값보다 작으면 400 PROGRESS_DECREASED */
  readonly completedAmount: number;
  readonly recordedAt?: string | null;
}

export interface ProgressResponse {
  readonly plan: StudyPlanView;
  readonly completedAmount: number;
  readonly remainingAmount: number | null;
  readonly recordedAt: string;
  /** 같은 Idempotency-Key 반복 요청이면 true(새로 저장하지 않음) */
  readonly duplicate: boolean;
}

/** 팀 학습 세션에 계획·과목·종류를 연결한다(PUT /api/student-nav/study-sessions/{id}/link, SPEC-018 결정 11) */
export interface SessionLinkRequest {
  readonly planId?: string | null;
  readonly subjectId?: string | null;
  readonly sessionType: SessionType;
}

/** 휴식 = 팀 학습 세션 일시정지 구간 */
export interface StudyBreakView {
  readonly startedAt: string;
  readonly endedAt: string | null;
}

/** 카메라(AI 추정) 지표. rate·coverage 는 관측이 부족하면 null */
export interface NavFocusSummary {
  readonly rate: number | null;
  readonly coverage: number | null;
  readonly determinateFrames: number;
  readonly expectedFrames: number;
  readonly undeterminedFrames: number;
  readonly focusedSeconds: number;
  readonly longestStreakSeconds: number;
  readonly absenceCount: number;
  readonly stateSeconds: Readonly<Partial<Record<FocusFrameState, number>>>;
}

export interface SessionSummary {
  readonly studySeconds: number;
  readonly breakSeconds: number;
  readonly netStudySeconds: number;
  /** 카메라 세션이 연결되지 않았으면 null */
  readonly focus: NavFocusSummary | null;
}

export interface NavStudySessionView {
  readonly sessionId: string;
  readonly planId: string | null;
  readonly subjectId: string | null;
  readonly subjectName: string | null;
  readonly sessionType: SessionType;
  /** 팀 세션 상태 */
  readonly state: "active" | "paused" | "ended";
  readonly startedAt: string;
  readonly endedAt: string | null;
  readonly breaks: readonly StudyBreakView[];
  readonly openBreak: StudyBreakView | null;
  readonly summary: SessionSummary;
}

export interface CurrentSessionResponse {
  readonly session: NavStudySessionView | null;
}

export interface ReflectionRequest {
  readonly satisfaction?: number | null;
  readonly memo?: string | null;
}

export interface ReflectionView {
  readonly date: string;
  readonly satisfaction: number | null;
  readonly memo: string | null;
  readonly updatedAt: string | null;
}

// ---- 리포트 공통 ----

export interface PlanCompletion {
  readonly done: number;
  readonly inProgress: number;
  /** 완료·진행 중이 아닌 계획(예정·건너뜀) */
  readonly missed: number;
  readonly total: number;
  readonly rate: number | null;
}

export interface FocusBlock {
  readonly rate: number | null;
  readonly coverage: number | null;
  readonly determinateFrames: number;
  readonly expectedFrames: number;
  readonly undeterminedFrames: number;
  readonly focusedSeconds: number;
  readonly stateSeconds: Readonly<Partial<Record<FocusFrameState, number>>>;
}

export interface CellView {
  readonly start: string;
  /** null = 결측(프레임 없음) */
  readonly state: FocusFrameState | null;
}

export interface HourView {
  readonly hour: number;
  readonly studySeconds: number;
  readonly netStudySeconds: number;
  readonly focusRate: number | null;
  readonly determinateFrames: number;
  /** 5분 칸 12개 */
  readonly cells: readonly CellView[];
}

export interface SubjectDayView {
  readonly subjectId: string | null;
  readonly name: string | null;
  readonly studySeconds: number;
  readonly netStudySeconds: number;
  readonly focusRate: number | null;
}

export interface DaySummaryView {
  readonly date: string;
  readonly studySeconds: number;
  readonly netStudySeconds: number;
  readonly longestStreakSeconds: number;
  readonly absenceCount: number;
  readonly planCompletion: PlanCompletion;
}

/** 과거 경향(확률 아님) */
export interface TendencyHour {
  readonly hour: number;
  readonly value: number;
  readonly determinateFrames: number;
  readonly observedDays: number;
}

export interface ForecastView {
  readonly date: string;
  readonly overall: number | null;
  readonly hours: readonly TendencyHour[];
  readonly best: TendencyHour | null;
  readonly worst: TendencyHour | null;
  readonly basis: string;
}

export type RoutineBlockType = "STUDY" | "BREAK" | "REVIEW";
export type RoutineBlockStatus = "PLANNED" | "DONE" | "SKIPPED";

export interface RoutineBlockView {
  readonly blockId: string;
  readonly planId: string | null;
  readonly planTitle: string | null;
  readonly subjectId: string | null;
  readonly subjectName: string | null;
  readonly startsAt: string;
  readonly endsAt: string;
  readonly type: RoutineBlockType;
  readonly label: string | null;
  readonly status: RoutineBlockStatus;
}

export interface RoutineView {
  readonly routineId: string;
  readonly date: string;
  readonly generatedBy: "RULE" | "EDITED";
  readonly algorithmVersion: string;
  readonly blocks: readonly RoutineBlockView[];
}

export interface DailyReport {
  readonly date: string;
  readonly timezone: string;
  readonly planCompletion: PlanCompletion;
  readonly studySeconds: number;
  readonly breakSeconds: number;
  readonly netStudySeconds: number;
  readonly focus: FocusBlock;
  readonly longestStreakSeconds: number;
  readonly absenceCount: number;
  readonly hourly: readonly HourView[];
  readonly subjects: readonly SubjectDayView[];
  readonly previous: DaySummaryView;
  readonly reflection: ReflectionView;
  readonly forecast: ForecastView;
  readonly routine: RoutineView | null;
  /** 반영된 마지막 15분 구간 끝 시각. 오늘은 최근 15분이 늦게 반영된다(SPEC-018 Q-05) */
  readonly dataAsOf: string | null;
  /** 관찰 상세 보관 기간(30일)이 지나 칸별 상세가 없는 날 */
  readonly detailExpired: boolean;
}

// ---- 주간 ----

export interface HeatCell {
  /** 0 = 월요일 */
  readonly dayIndex: number;
  /** 2시간 블록 시작 시각 */
  readonly hour: number;
  /** 판정 가능 프레임 15장 미만이면 null(미측정) */
  readonly focusRate: number | null;
  readonly determinateFrames: number;
}

export interface WeekDayView {
  readonly date: string;
  readonly studySeconds: number;
  readonly netStudySeconds: number;
  readonly focusRate: number | null;
}

export interface HabitView {
  readonly rule: "NOT_ENOUGH_DATA" | "GOLDEN_TIME" | "EVENING_DROP" | "STREAK" | string;
  readonly message: string;
  readonly evidence: string;
}

export interface WeeklyReport {
  readonly weekStart: string;
  readonly weekEnd: string;
  readonly timezone: string;
  /** 순공률 = 순공시간 / 공부시간 */
  readonly netStudyRatio: number | null;
  readonly previousNetStudyRatio: number | null;
  /** 지난주 대비 차이(비율 차, 0.12 = +12%p) */
  readonly netStudyRatioDelta: number | null;
  readonly planCompletion: PlanCompletion;
  readonly selfStudyRatio: number | null;
  readonly previousSelfStudyRatio: number | null;
  readonly selfStudyRatioDelta: number | null;
  readonly heatmapHours: readonly number[];
  readonly heatmap: readonly HeatCell[];
  readonly days: readonly WeekDayView[];
  readonly studySeconds: number;
  readonly netStudySeconds: number;
  readonly previousStudySeconds: number;
  readonly previousNetStudySeconds: number;
  readonly focusRate: number | null;
  readonly habits: readonly HabitView[];
}

// ---- 월간 ----

export interface CalendarDay {
  readonly date: string;
  readonly studySeconds: number;
  readonly netStudySeconds: number;
  readonly plansDone: number;
  readonly plansTotal: number;
  readonly focusRate: number | null;
}

export interface WeekAmount {
  readonly weekStart: string;
  readonly netStudySeconds: number;
}

export interface SubjectMonthView {
  readonly subjectId: string | null;
  readonly name: string | null;
  readonly studySeconds: number;
  readonly netStudySeconds: number;
  readonly share: number | null;
  readonly plannedSeconds: number;
  /** 순공시간 / 계획 예상 시간 */
  readonly targetRatio: number | null;
  readonly focusRate: number | null;
  readonly weekly: readonly WeekAmount[];
}

export interface MonthlyReport {
  readonly month: string;
  readonly timezone: string;
  readonly calendar: readonly CalendarDay[];
  readonly subjects: readonly SubjectMonthView[];
  readonly studySeconds: number;
  readonly netStudySeconds: number;
  readonly plansDone: number;
  readonly plansTotal: number;
  readonly focusRate: number | null;
  readonly studyDays: number;
}

// ---- 내비게이션(홈) ----

export type EtaBasis = "PLAN" | "SUBJECT" | "INITIAL" | "NONE";

export interface EtaView {
  readonly basis: EtaBasis;
  readonly seconds: number | null;
  readonly lowSeconds: number | null;
  readonly highSeconds: number | null;
}

export interface PlanWithEta {
  readonly plan: StudyPlanView;
  /** 완료·건너뜀 계획은 null */
  readonly eta: EtaView | null;
}

export interface ProgressView {
  readonly rate: number | null;
  readonly plansDone: number;
  readonly plansTotal: number;
  readonly remainingPlans: number;
}

export interface TotalEtaView {
  readonly seconds: number | null;
  readonly lowSeconds: number | null;
  readonly highSeconds: number | null;
  readonly plannedBreakSeconds: number;
  readonly finishAt: string | null;
  readonly estimatedPlans: number;
  readonly unestimatedPlans: number;
}

export type BudgetKey = FocusFrameState | "BREAK" | "MISSING";

export interface BudgetItem {
  readonly key: BudgetKey;
  readonly seconds: number;
}

export interface BudgetView {
  readonly items: readonly BudgetItem[];
  readonly cameraNetSeconds: number;
  readonly observedSeconds: number;
  readonly missingSeconds: number;
}

export interface CurrentFocusView {
  readonly sessionId: string;
  readonly windowMinutes: number;
  readonly rate: number | null;
  readonly coverage: number | null;
  readonly baseRate: number | null;
}

export interface BreakSuggestionView {
  readonly trigger: "TIME" | "DROP";
  readonly message: string;
  readonly suggestedAt: string;
}

export interface BreakRuleView {
  readonly blockMinutes: number;
  readonly breakMinutes: number;
  readonly netSinceBreakSeconds: number;
  readonly suggestion: BreakSuggestionView | null;
}

export interface NavigationResponse {
  readonly date: string;
  readonly serverTime: string;
  readonly progress: ProgressView;
  readonly eta: TotalEtaView;
  readonly plans: readonly PlanWithEta[];
  readonly routine: RoutineView | null;
  readonly budget: BudgetView;
  readonly currentFocus: CurrentFocusView | null;
  readonly session: NavStudySessionView | null;
  readonly breakRule: BreakRuleView;
}

export interface AvailabilityWindow {
  /** 1(월) ~ 7(일) */
  readonly weekday: number;
  /** HH:mm[:ss] */
  readonly start: string;
  readonly end: string;
}

export interface RoutineResponse {
  readonly routine: RoutineView | null;
}

// ---- 학습 성향 진단·선택과목 추천(SPEC-018-WI-07) ----
// 문항·채점표·과목 카탈로그·진로 연계표는 서버의 버전 붙은 자료 파일에서 온다. example=true 면 "예시(검증 전)" 자료다.

export interface AssessmentOptionView { readonly id: string; readonly text: string }
export interface AssessmentQuestionView { readonly id: string; readonly text: string; readonly options: readonly AssessmentOptionView[] }

export interface AssessmentTypeScore {
  readonly code: string;
  readonly label: string;
  readonly description: string;
  readonly points: number;
  readonly maxPoints: number;
  /** 0~1 (유형 점수 / 유형 최대 점수) */
  readonly ratio: number;
}

export interface AssessmentResultView {
  readonly resultId: string;
  readonly version: string;
  readonly submittedAt: string;
  /** 지금 문항 버전으로 낸 결과인지 */
  readonly currentVersion: boolean;
  readonly top: readonly AssessmentTypeScore[];
  readonly scores: readonly AssessmentTypeScore[];
}

export interface AssessmentView {
  readonly version: string;
  readonly title: string;
  readonly example: boolean;
  readonly notice: string;
  readonly questions: readonly AssessmentQuestionView[];
  readonly latest: AssessmentResultView | null;
  readonly history: readonly AssessmentResultView[];
}

export interface AssessmentSubmitRequest { readonly version: string; readonly answers: Readonly<Record<string, string>> }

export type AchievementScale = "SCORE_100" | "LEVEL_AE";

export interface CatalogSubjectView {
  readonly code: string;
  readonly name: string;
  readonly group: string;
  readonly grades: readonly number[];
  readonly prerequisites: readonly string[];
  readonly description: string;
}

export interface CareerOptionView { readonly code: string; readonly name: string }

export interface SubjectSelfReport {
  readonly subjectCode: string;
  /** 1~5 자기보고 흥미 */
  readonly interest: number | null;
  readonly achievementScale: AchievementScale | null;
  /** SCORE_100: "0"~"100", LEVEL_AE: "A"~"E" */
  readonly achievementValue: string | null;
  readonly completed: boolean;
}

export interface SubjectCandidate {
  readonly subjectCode: string;
  readonly name: string;
  readonly group: string;
  /** 적합 점수(참고, 0~1). 근거가 부족하면 null */
  readonly score: number | null;
  readonly career: number | null;
  readonly careerLevel: "CORE" | "RECOMMENDED" | "RELATED" | null;
  readonly careerName: string | null;
  readonly interest: number | null;
  readonly achievement: number | null;
  readonly engagement: number | null;
  readonly engagementNote: string | null;
  readonly signals: number;
  readonly fewSignals: boolean;
  readonly reasons: readonly string[];
}

export interface SubjectPathView {
  readonly careerCode: string;
  readonly careerName: string;
  readonly name: string;
  readonly subjectCodes: readonly string[];
  readonly subjectNames: readonly string[];
  readonly score: number;
  readonly availableRatio: number;
}

export interface SubjectExcluded { readonly subjectCode: string; readonly name: string; readonly reason: string }

export interface SubjectRecommendResult {
  readonly status: "ok" | "needs_input";
  readonly message: string | null;
  readonly recommendations: readonly SubjectCandidate[];
  readonly candidates: readonly SubjectCandidate[];
  readonly paths: readonly SubjectPathView[];
  readonly excluded: readonly SubjectExcluded[];
}

export interface SubjectRecommendationView {
  readonly recommendationId: string;
  readonly generatedAt: string;
  readonly algorithmVersion: string;
  readonly catalogVersion: string;
  readonly currentCatalog: boolean;
  readonly weights: Readonly<Record<"career" | "interest" | "achievement" | "engagement", number>>;
  readonly input: { readonly grade: number; readonly careers: readonly string[] } & Readonly<Record<string, unknown>>;
  readonly result: SubjectRecommendResult;
}

export interface SubjectGuidanceView {
  readonly catalogVersion: string;
  readonly example: boolean;
  readonly curriculum: string;
  readonly notice: string;
  readonly subjects: readonly CatalogSubjectView[];
  readonly careerOptions: readonly CareerOptionView[];
  readonly selfReports: readonly SubjectSelfReport[];
  readonly careers: readonly string[];
  readonly weights: Readonly<Record<"career" | "interest" | "achievement" | "engagement", number>>;
  readonly latest: SubjectRecommendationView | null;
}
