// 팀 서버 세션 쿠키 + CSRF 로 API 를 부른다(ADR-0007). 토큰·비밀번호를 저장하지 않는다.

export class ApiRequestError extends Error {
  constructor(readonly status: number, readonly code: string, message: string) {
    super(message);
    this.name = "ApiRequestError";
  }
}

type Method = "GET" | "POST" | "PUT" | "PATCH" | "DELETE";

let csrfToken: string | null = null;

async function csrf(fetcher: typeof fetch): Promise<string> {
  if (csrfToken) return csrfToken;
  const r = await fetcher("/api/auth/csrf", { credentials: "same-origin", cache: "no-store" });
  if (!r.ok) throw new ApiRequestError(r.status, "csrf_unavailable", "요청 확인 정보를 받지 못했습니다.");
  const body = (await r.json()) as { token?: unknown };
  if (typeof body.token !== "string") throw new ApiRequestError(500, "csrf_unavailable", "요청 확인 정보를 받지 못했습니다.");
  csrfToken = body.token;
  return csrfToken;
}

const FALLBACK: Record<number, string> = {
  400: "입력 값을 확인해 주세요.", 401: "로그인이 필요합니다.", 403: "권한이 없습니다.", 404: "찾을 수 없습니다.",
  409: "다른 변경과 겹쳤습니다. 새로고침 후 다시 시도해 주세요.", 503: "잠시 후 다시 시도해 주세요.",
};

export async function request<T>(path: string, init: { method?: Method; body?: unknown; idempotencyKey?: string } = {},
  fetcher: typeof fetch = globalThis.fetch.bind(globalThis)): Promise<T> {
  const method = init.method ?? "GET";
  const headers: Record<string, string> = { Accept: "application/json" };
  if (init.body !== undefined) headers["Content-Type"] = "application/json";
  if (init.idempotencyKey) headers["Idempotency-Key"] = init.idempotencyKey;
  for (let attempt = 0; attempt < 2; attempt += 1) {
    if (method !== "GET") headers["X-CSRF-TOKEN"] = await csrf(fetcher);
    let r: Response;
    try {
      r = await fetcher(path, { method, headers, credentials: "same-origin", cache: "no-store",
        body: init.body === undefined ? undefined : JSON.stringify(init.body) });
    } catch {
      throw new ApiRequestError(0, "network_error", "연결이 원활하지 않습니다. 인터넷 연결을 확인해 주세요.");
    }
    if (r.status === 403 && method !== "GET" && attempt === 0) {
      const code = await peekCode(r.clone());
      if (code === "csrf_rejected") { csrfToken = null; continue; }
    }
    if (r.status === 204) return undefined as T;
    if (!r.ok) {
      let body: { code?: string; status?: string; message?: string } = {};
      try { body = (await r.json()) as typeof body; } catch { /* 본문 없음 */ }
      throw new ApiRequestError(r.status, body.code ?? body.status ?? `http_${r.status}`, body.message ?? FALLBACK[r.status] ?? "요청을 처리하지 못했습니다.");
    }
    return (await r.json()) as T;
  }
  throw new ApiRequestError(403, "csrf_rejected", "요청을 확인하지 못했습니다. 다시 시도해 주세요.");
}

async function peekCode(r: Response): Promise<string | null> {
  try { return ((await r.json()) as { code?: string }).code ?? null; } catch { return null; }
}

/** 로그아웃·계정 전환 시 CSRF 토큰을 다시 받게 한다 */
export function resetCsrf() { csrfToken = null; }

export function newRequestKey(): string {
  return typeof crypto !== "undefined" && "randomUUID" in crypto ? crypto.randomUUID().replace(/-/g, "")
    : `${Date.now().toString(36)}${Math.random().toString(36).slice(2)}`;
}
