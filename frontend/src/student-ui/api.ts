import type {
  AssessmentResultView, AssessmentSubmitRequest, AssessmentView, SubjectGuidanceView, SubjectRecommendationView, SubjectSelfReport,
  AvailabilityWindow, CurrentSessionResponse, DailyReport, MonthlyReport, NavigationResponse, NavStudySessionView, PlanCreateRequest,
  PlanUpdateRequest, ProgressResponse, ReflectionRequest, ReflectionView, RoutineResponse, RoutineView, SessionLinkRequest, StudentMe,
  StudyPlanView, SubjectView, WeeklyReport,
} from "@runners-high/contracts";
import { ApiRequestError, newRequestKey, request } from "../ui/http";

// 학생 학습 내비게이션 API(/api/student-nav/**, SPEC-018-WI-04). 학생 ID 는 보내지 않는다(서버가 로그인 계정에서 정함).
// 학습 시작·휴식·종료는 팀 학습 세션 명령(StudyWorkspaceController.command)으로 하고, 여기서는 계획 연결만 한다.

export { ApiRequestError as StudentNavError };

export interface StudentNavApi {
  me(): Promise<StudentMe>;
  subjects(): Promise<SubjectView[]>;
  plans(date: string): Promise<StudyPlanView[]>;
  createPlan(body: PlanCreateRequest): Promise<StudyPlanView>;
  updatePlan(planId: string, body: PlanUpdateRequest): Promise<StudyPlanView>;
  deletePlan(planId: string): Promise<void>;
  progress(planId: string, completedAmount: number, requestKey: string): Promise<ProgressResponse>;
  currentSession(): Promise<CurrentSessionResponse>;
  session(sessionId: string): Promise<NavStudySessionView>;
  linkSession(sessionId: string, body: SessionLinkRequest): Promise<NavStudySessionView>;
  reflection(date: string): Promise<ReflectionView>;
  saveReflection(date: string, body: ReflectionRequest): Promise<ReflectionView>;
  navigation(): Promise<NavigationResponse>;
  daily(date: string): Promise<DailyReport>;
  weekly(weekStart: string): Promise<WeeklyReport>;
  monthly(month: string): Promise<MonthlyReport>;
  availabilities(): Promise<AvailabilityWindow[]>;
  saveAvailabilities(windows: AvailabilityWindow[]): Promise<AvailabilityWindow[]>;
  routine(date: string): Promise<RoutineResponse>;
  generateRoutine(date: string): Promise<RoutineView>;
  updateBlock(blockId: string, body: { startsAt?: string; endsAt?: string; status?: string }): Promise<RoutineView>;
  breakDecision(sessionId: string, trigger: string, decision: "ACCEPTED" | "SKIPPED"): Promise<void>;
  assessment(): Promise<AssessmentView>;
  submitAssessment(body: AssessmentSubmitRequest): Promise<AssessmentResultView>;
  subjectGuidance(): Promise<SubjectGuidanceView>;
  saveSelfReports(items: readonly SubjectSelfReport[]): Promise<SubjectGuidanceView>;
  saveCareers(careers: readonly string[]): Promise<SubjectGuidanceView>;
  recommendSubjects(grade: number): Promise<SubjectRecommendationView>;
}

export function createStudentNavApi(): StudentNavApi {
  const b = "/api/student-nav";
  const q = encodeURIComponent;
  return {
    me: () => request(`${b}/me`),
    subjects: () => request(`${b}/subjects`),
    plans: (date) => request(`${b}/study-plans?date=${q(date)}`),
    createPlan: (body) => request(`${b}/study-plans`, { method: "POST", body }),
    updatePlan: (id, body) => request(`${b}/study-plans/${q(id)}`, { method: "PATCH", body }),
    deletePlan: (id) => request(`${b}/study-plans/${q(id)}`, { method: "DELETE" }),
    progress: (id, completedAmount, key) => request(`${b}/study-plans/${q(id)}/progress`, { method: "POST", body: { completedAmount }, idempotencyKey: key }),
    currentSession: () => request(`${b}/study-sessions/current`),
    session: (id) => request(`${b}/study-sessions/${q(id)}`),
    linkSession: (id, body) => request(`${b}/study-sessions/${q(id)}/link`, { method: "PUT", body }),
    reflection: (date) => request(`${b}/reflections/${q(date)}`),
    saveReflection: (date, body) => request(`${b}/reflections/${q(date)}`, { method: "PUT", body }),
    navigation: () => request(`${b}/navigation`),
    daily: (date) => request(`${b}/reports/daily?date=${q(date)}`),
    weekly: (weekStart) => request(`${b}/reports/weekly?weekStart=${q(weekStart)}`),
    monthly: (month) => request(`${b}/reports/monthly?month=${q(month)}`),
    availabilities: () => request(`${b}/availabilities`),
    saveAvailabilities: (windows) => request(`${b}/availabilities`, { method: "PUT", body: { windows } }),
    routine: (date) => request(`${b}/routines?date=${q(date)}`),
    generateRoutine: (date) => request(`${b}/routines?date=${q(date)}`, { method: "POST" }),
    updateBlock: (id, body) => request(`${b}/routines/blocks/${q(id)}`, { method: "PATCH", body }),
    breakDecision: (sessionId, trigger, decision) => request(`${b}/break-suggestions`, { method: "POST", body: { sessionId, trigger, decision } }),
    assessment: () => request(`${b}/assessment`),
    submitAssessment: (body) => request(`${b}/assessment/results`, { method: "POST", body }),
    subjectGuidance: () => request(`${b}/subject-guidance`),
    saveSelfReports: (items) => request(`${b}/subject-guidance/self-reports`, { method: "PUT", body: { items } }),
    saveCareers: (careers) => request(`${b}/subject-guidance/careers`, { method: "PUT", body: { careers } }),
    recommendSubjects: (grade) => request(`${b}/subject-guidance/recommendations`, { method: "POST", body: { grade } }),
  };
}

/** 쓰기 요청 중복 방지 키 */
export function requestKey(): string {
  return newRequestKey();
}
