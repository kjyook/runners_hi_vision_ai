import type {
  ApiError,
  AvailabilityWindow,
  BreakSource,
  CurrentSessionResponse,
  DailyReport,
  MonthlyReport,
  NavigationResponse,
  PlanCreateRequest,
  PlanUpdateRequest,
  ProgressResponse,
  ReflectionRequest,
  ReflectionView,
  RoutineResponse,
  RoutineView,
  SessionStartRequest,
  StudentMe,
  StudyBreakView,
  StudyPlanView,
  NavStudySessionView,
  SubjectView,
  WeeklyReport,
} from "@runners-high/contracts";

// 학생 학습 내비게이션 API 클라이언트(SPEC-017). 토큰은 Authorization 헤더로만 보내고 URL·로그에 남기지 않는다.
// 학생 ID 는 보내지 않는다(서버가 토큰에서 정함).

export class StudentNavError extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = "StudentNavError";
    this.status = status;
    this.code = code;
  }
}

type FetchLike = (input: string, init?: RequestInit) => Promise<Response>;

export interface StudentNavApi {
  me(): Promise<StudentMe>;
  subjects(): Promise<SubjectView[]>;
  plans(date: string): Promise<StudyPlanView[]>;
  createPlan(body: PlanCreateRequest): Promise<StudyPlanView>;
  updatePlan(planId: number, body: PlanUpdateRequest): Promise<StudyPlanView>;
  deletePlan(planId: number): Promise<void>;
  progress(planId: number, completedAmount: number, requestKey: string): Promise<ProgressResponse>;
  currentSession(): Promise<CurrentSessionResponse>;
  startSession(body: SessionStartRequest, requestKey: string): Promise<NavStudySessionView>;
  finishSession(sessionId: number): Promise<NavStudySessionView>;
  startBreak(sessionId: number, source: BreakSource): Promise<StudyBreakView>;
  endBreak(breakId: number): Promise<StudyBreakView>;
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
  updateBlock(blockId: number, body: { startsAt?: string; endsAt?: string; status?: string }): Promise<RoutineView>;
  breakDecision(sessionId: number, trigger: string, decision: "ACCEPTED" | "SKIPPED"): Promise<void>;
}

export function createStudentNavApi(baseUrl: string, token: string, fetchImpl: FetchLike = (i, init) => fetch(i, init)): StudentNavApi {
  async function call(path: string, init: RequestInit = {}): Promise<Response> {
    const res = await fetchImpl(new URL(path, baseUrl).toString(), {
      ...init,
      cache: "no-store",
      headers: {
        Authorization: `Bearer ${token}`,
        ...(init.body ? { "Content-Type": "application/json" } : {}),
        ...(init.headers ?? {}),
      },
    });
    if (!res.ok) throw await toError(res);
    return res;
  }
  async function json<T>(path: string, init?: RequestInit): Promise<T> {
    return (await (await call(path, init)).json()) as T;
  }
  const q = encodeURIComponent;

  return {
    me: () => json("/api/student/me"),
    subjects: () => json("/api/student/subjects"),
    plans: (date) => json(`/api/student/study-plans?date=${q(date)}`),
    createPlan: (body) => json("/api/student/study-plans", { method: "POST", body: JSON.stringify(body) }),
    updatePlan: (id, body) => json(`/api/student/study-plans/${id}`, { method: "PATCH", body: JSON.stringify(body) }),
    deletePlan: async (id) => { await call(`/api/student/study-plans/${id}`, { method: "DELETE" }); },
    progress: (id, completedAmount, key) => json(`/api/student/study-plans/${id}/progress`, {
      method: "POST", body: JSON.stringify({ completedAmount }), headers: { "Idempotency-Key": key },
    }),
    currentSession: () => json("/api/student/study-sessions/current"),
    startSession: (body, key) => json("/api/student/study-sessions", {
      method: "POST", body: JSON.stringify(body), headers: { "Idempotency-Key": key },
    }),
    finishSession: (id) => json(`/api/student/study-sessions/${id}/finish`, { method: "PATCH" }),
    startBreak: (id, source) => json(`/api/student/study-sessions/${id}/breaks`, { method: "POST", body: JSON.stringify({ source }) }),
    endBreak: (id) => json(`/api/student/breaks/${id}/end`, { method: "PATCH" }),
    reflection: (date) => json(`/api/student/reflections/${q(date)}`),
    saveReflection: (date, body) => json(`/api/student/reflections/${q(date)}`, { method: "PUT", body: JSON.stringify(body) }),
    navigation: () => json("/api/student/navigation"),
    daily: (date) => json(`/api/student/reports/daily?date=${q(date)}`),
    weekly: (weekStart) => json(`/api/student/reports/weekly?weekStart=${q(weekStart)}`),
    monthly: (month) => json(`/api/student/reports/monthly?month=${q(month)}`),
    availabilities: () => json("/api/student/availabilities"),
    saveAvailabilities: (windows) => json("/api/student/availabilities", { method: "PUT", body: JSON.stringify({ windows }) }),
    routine: (date) => json(`/api/student/routines?date=${q(date)}`),
    generateRoutine: (date) => json(`/api/student/routines?date=${q(date)}`, { method: "POST" }),
    updateBlock: (id, body) => json(`/api/student/routines/blocks/${id}`, { method: "PATCH", body: JSON.stringify(body) }),
    breakDecision: async (sessionId, trigger, decision) => {
      await call("/api/student/break-suggestions", { method: "POST", body: JSON.stringify({ sessionId, trigger, decision }) });
    },
  };
}

async function toError(res: Response): Promise<StudentNavError> {
  let body: Partial<ApiError> = {};
  try {
    body = (await res.json()) as Partial<ApiError>;
  } catch {
    // 본문 없음
  }
  const fallback = res.status === 401 ? "인증이 만료되었거나 올바르지 않습니다."
    : res.status === 403 ? "접근 권한이 없습니다(학생 토큰이 필요합니다)." : "요청을 처리하지 못했습니다.";
  return new StudentNavError(res.status, body.code ?? `HTTP_${res.status}`, body.message ?? fallback);
}

/** 쓰기 요청 중복 방지 키(같은 동작을 다시 보낼 때는 같은 키를 쓴다) */
export function requestKey(): string {
  const c = globalThis.crypto as Crypto | undefined;
  if (c && typeof c.randomUUID === "function") return c.randomUUID();
  return `k-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}
