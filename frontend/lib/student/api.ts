import type { SessionState, VisionFrameMetadata, VisionFrameStatus, VisionIngestResponse, VisionMe, VisionSessionStatus } from "@runners-high/contracts";

// 학생 기기 → supervisor-api. 토큰은 Authorization 헤더로만 보낸다.

/** retryable: 네트워크·5xx·429 는 다시 보낼 수 있음, 그 외 4xx 는 요청 자체 문제 */
export class StudentApiError extends Error {
  readonly status: number;
  readonly retryable: boolean;
  constructor(message: string, status: number, retryable: boolean) {
    super(message);
    this.name = "StudentApiError";
    this.status = status;
    this.retryable = retryable;
  }
}

type FetchLike = (input: string, init?: RequestInit) => Promise<Response>;

export interface StudentApi {
  me(): Promise<VisionMe>;
  /** 캡처 이미지(선택)와 분석 결과를 multipart 로 보낸다. 202 ACCEPTED / 200 DUPLICATE */
  sendFrame(metadata: VisionFrameMetadata, image: Blob | null): Promise<VisionIngestResponse>;
  frameStatus(frameId: string): Promise<VisionFrameStatus>;
  /** 200 반영(APPLIED/UNCHANGED) · 202 처리 중(IN_PROGRESS → sessionStatus 로 확인) · 503 미반영(다시 시도) */
  updateSession(sessionId: string, state: Exclude<SessionState, "NONE">): Promise<VisionSessionStatus>;
  sessionStatus(sessionId: string): Promise<VisionSessionStatus>;
}

export function createStudentApi(baseUrl: string, token: string, fetchImpl: FetchLike = (i, init) => fetch(i, init)): StudentApi {
  const auth = { Authorization: `Bearer ${token}` };
  const url = (path: string) => new URL(path, baseUrl).toString();

  async function call(path: string, init: RequestInit): Promise<Response> {
    let res: Response;
    try {
      res = await fetchImpl(url(path), { cache: "no-store", ...init, headers: { ...auth, ...(init.headers ?? {}) } });
    } catch {
      throw new StudentApiError("서버에 연결하지 못했습니다.", 0, true);
    }
    if (!res.ok) {
      let message = `HTTP ${res.status}`;
      try {
        const body = (await res.json()) as { message?: string };
        if (body.message) message = body.message;
      } catch {
        // 본문 없음
      }
      // 5xx·429 는 다시 시도, 그 외 4xx 는 요청 자체 문제
      throw new StudentApiError(message, res.status, res.status >= 500 || res.status === 429);
    }
    return res;
  }

  return {
    async me() {
      return (await (await call("/api/vision/me", { method: "GET" })).json()) as VisionMe;
    },
    async sendFrame(metadata, image) {
      const form = new FormData();
      form.append("metadata", new Blob([JSON.stringify(metadata)], { type: "application/json" }));
      if (image) form.append("image", image, `${metadata.frameId}.jpg`);
      return (await (await call("/api/vision/frames", { method: "POST", body: form })).json()) as VisionIngestResponse;
    },
    async frameStatus(frameId) {
      return (await (await call(`/api/vision/frames/${encodeURIComponent(frameId)}`, { method: "GET" })).json()) as VisionFrameStatus;
    },
    async updateSession(sessionId, state) {
      const res = await call(`/api/vision/sessions/${encodeURIComponent(sessionId)}`, {
        method: "PATCH",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ state }),
      });
      return (await res.json()) as VisionSessionStatus;
    },
    async sessionStatus(sessionId) {
      return (await (await call(`/api/vision/sessions/${encodeURIComponent(sessionId)}`, { method: "GET" })).json()) as VisionSessionStatus;
    },
  };
}
