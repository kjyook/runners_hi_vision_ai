import type {
  ApiError,
  ClassroomOverview,
  ClassroomSummary,
  StudentReport,
  StudentDetailResponse,
  StudentListResponse,
  SupervisorAlert,
  SupervisorMe,
} from "@runners-high/contracts";

// 감독관 API 클라이언트. 토큰은 Authorization 헤더로만 보내고 URL·로그에 남기지 않는다.

export class ApiRequestError extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = "ApiRequestError";
    this.status = status;
    this.code = code;
  }
}

export type AlertFilter = "OPEN" | "ACKNOWLEDGED" | "ALL";

export interface SupervisorApi {
  me(): Promise<SupervisorMe>;
  students(): Promise<StudentListResponse>;
  student(studentId: number): Promise<StudentDetailResponse>;
  alerts(filter?: AlertFilter): Promise<SupervisorAlert[]>;
  acknowledge(alertId: number): Promise<SupervisorAlert>;
  /** SPEC-015: 반 목록·반별 최근 10분 몰입률 */
  classrooms(): Promise<ClassroomSummary[]>;
  /** SPEC-015: 반 현황(요약·반 비교·학생 행·시간대별 몰입률) */
  overview(classroomId: number): Promise<ClassroomOverview>;
  /** SPEC-015: 학생 리포트(최근 N분 지표·1분 타임라인) */
  report(studentId: number, minutes?: number): Promise<StudentReport>;
  /** 근거 이미지 원본(권한 검증 API). 없으면 null */
  image(path: string, signal?: AbortSignal): Promise<Blob | null>;
}

type FetchLike = (input: string, init?: RequestInit) => Promise<Response>;

export function supervisorApiBaseUrl(): string {
  // NEXT_PUBLIC_ 값은 빌드 시 번들에 들어간다. 비밀 값이 아닌 API 주소만 둔다.
  const configured = process.env.NEXT_PUBLIC_SUPERVISOR_API_URL;
  return (configured && configured.trim()) || "http://127.0.0.1:8080";
}

/** http(s)://host → ws(s)://host/ws */
export function supervisorWsUrl(apiBase: string): string {
  const url = new URL("/ws", apiBase);
  url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
  return url.toString();
}

export function createSupervisorApi(baseUrl: string, token: string, fetchImpl: FetchLike = (i, init) => fetch(i, init)): SupervisorApi {
  const headers = { Authorization: `Bearer ${token}` };

  async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
    const res = await fetchImpl(new URL(path, baseUrl).toString(), {
      ...init,
      cache: "no-store",
      headers: { ...headers, ...(init.body ? { "Content-Type": "application/json" } : {}), ...(init.headers ?? {}) },
    });
    if (!res.ok) throw await toError(res);
    return (await res.json()) as T;
  }

  return {
    me: () => request<SupervisorMe>("/api/supervisor/me"),
    students: () => request<StudentListResponse>("/api/supervisor/students"),
    student: (id) => request<StudentDetailResponse>(`/api/supervisor/students/${encodeURIComponent(String(id))}`),
    alerts: (filter = "ALL") => request<SupervisorAlert[]>(`/api/supervisor/alerts?status=${filter}&limit=200`),
    acknowledge: (id) =>
      request<SupervisorAlert>(`/api/supervisor/alerts/${encodeURIComponent(String(id))}/acknowledge`, { method: "PATCH" }),
    classrooms: () => request<ClassroomSummary[]>("/api/supervisor/classrooms"),
    overview: (id) => request<ClassroomOverview>(`/api/supervisor/classrooms/${encodeURIComponent(String(id))}/overview`),
    report: (id, minutes = 60) =>
      request<StudentReport>(`/api/supervisor/students/${encodeURIComponent(String(id))}/report?minutes=${minutes}`),
    async image(path, signal) {
      if (!path.startsWith("/api/supervisor/")) return null; // 서버가 준 감독관 API 경로만 요청
      const res = await fetchImpl(new URL(path, baseUrl).toString(), { headers, cache: "no-store", signal });
      if (res.status === 404) return null;
      if (!res.ok) throw await toError(res);
      return res.blob();
    },
  };
}

async function toError(res: Response): Promise<ApiRequestError> {
  let body: Partial<ApiError> = {};
  try {
    body = (await res.json()) as Partial<ApiError>;
  } catch {
    // 본문 없음
  }
  const fallback = res.status === 401 ? "인증이 만료되었거나 올바르지 않습니다." : res.status === 403 ? "접근 권한이 없습니다." : "요청을 처리하지 못했습니다.";
  return new ApiRequestError(res.status, body.code ?? `HTTP_${res.status}`, body.message ?? fallback);
}
