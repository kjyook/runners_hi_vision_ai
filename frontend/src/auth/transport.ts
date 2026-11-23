import { loginIdPattern, parseLoginCsrf, parseLoginSession, type LoginSessionView } from "@runners-high/contracts";

export type AuthErrorCode = "invalid_input" | "invalid_credentials" | "unauthenticated" | "csrf_rejected"
  | "too_many_attempts" | "temporarily_unavailable" | "invalid_response" | "network_error" | "timeout" | "aborted";
export class AuthClientError extends Error {
  constructor(readonly code: AuthErrorCode, readonly retryAfterSeconds: number | null = null) {
    super(code); this.name = "AuthClientError";
  }
}
export interface AuthTransport {
  session(signal?: AbortSignal): Promise<LoginSessionView | null>;
  login(loginId: string, password: string): Promise<LoginSessionView>;
  logout(): Promise<void>;
}
export interface AuthTransportOptions {
  readonly fetch?: typeof fetch;
  readonly timeoutMs?: number;
}
const FAILURE_CODES: Readonly<Record<number, AuthErrorCode>> = {
  401: "unauthenticated", 403: "csrf_rejected", 429: "too_many_attempts", 503: "temporarily_unavailable",
};
function failure(response: Response, login = false): AuthClientError {
  const code = response.status === 401 && login ? "invalid_credentials" : FAILURE_CODES[response.status] ?? "invalid_response";
  const raw = response.headers.get("Retry-After");
  const seconds = code === "too_many_attempts" && raw !== null && /^\d{1,6}$/.test(raw) ? Number(raw) : null;
  return new AuthClientError(code, seconds !== null && seconds <= 86_400 ? seconds : null);
}
async function json(response: Response, limit: number): Promise<unknown> {
  if (!/^application\/json(?:\s*;|$)/i.test(response.headers.get("Content-Type") ?? "")) throw new AuthClientError("invalid_response");
  if (!response.body) throw new AuthClientError("invalid_response");
  const reader = response.body.getReader(); const parts: Uint8Array[] = []; let size = 0;
  try {
    for (;;) {
      const part = await reader.read();
      if (part.done) break;
      size += part.value.byteLength;
      if (size > limit) { await reader.cancel(); throw new AuthClientError("invalid_response"); }
      parts.push(part.value);
    }
    const bytes = new Uint8Array(size); let offset = 0;
    for (const part of parts) { bytes.set(part, offset); offset += part.byteLength; }
    try { return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes)); }
    catch { throw new AuthClientError("invalid_response"); }
  } finally { reader.releaseLock(); }
}

/** Same-origin cookie authentication. Credentials and CSRF tokens are never persisted in web storage. */
export function createAuthTransport(options: AuthTransportOptions = {}): AuthTransport {
  const fetcher = options.fetch ?? globalThis.fetch.bind(globalThis);
  const timeoutMs = options.timeoutMs ?? 15_000;
  if (!Number.isSafeInteger(timeoutMs) || timeoutMs <= 0 || timeoutMs > 120_000) throw new AuthClientError("invalid_input");
  async function request<T>(path: string, init: RequestInit, consume: (response: Response) => Promise<T>, signal?: AbortSignal): Promise<T> {
    const controller = new AbortController(); let timedOut = false;
    const abort = () => controller.abort();
    if (signal?.aborted) throw new AuthClientError("aborted");
    signal?.addEventListener("abort", abort, { once: true });
    const timer = setTimeout(() => { timedOut = true; controller.abort(); }, timeoutMs);
    try {
      const response = await fetcher(path, { ...init, signal: controller.signal, credentials: "same-origin",
        mode: "same-origin", cache: "no-store", redirect: "error" });
      const result = await consume(response);
      if (controller.signal.aborted) throw new AuthClientError(timedOut ? "timeout" : "aborted");
      return result;
    } catch (error) {
      if (controller.signal.aborted) throw new AuthClientError(timedOut ? "timeout" : "aborted");
      if (error instanceof AuthClientError) throw error;
      throw new AuthClientError("network_error");
    } finally { clearTimeout(timer); signal?.removeEventListener("abort", abort); }
  }
  const csrf = () => request("/api/auth/csrf", { method: "GET" }, async (response) => {
    if (response.status !== 200) throw failure(response);
    const parsed = parseLoginCsrf(await json(response, 8192));
    if (!parsed) throw new AuthClientError("invalid_response");
    return parsed;
  });
  const session = (signal?: AbortSignal) => request("/api/auth/session", { method: "GET" }, async (response) => {
    if (response.status === 401) return null;
    if (response.status !== 200) throw failure(response);
    const parsed = parseLoginSession(await json(response, 2 * 1024 * 1024));
    if (!parsed) throw new AuthClientError("invalid_response");
    return parsed;
  }, signal);
  return {
    session,
    async login(rawLoginId, password) {
      const loginId = rawLoginId.trim().toLowerCase();
      if (!loginIdPattern.test(loginId) || typeof password !== "string" || password.length === 0 || password.length > 1024)
        throw new AuthClientError("invalid_input");
      const token = await csrf();
      await request("/api/auth/login", { method: "POST", headers: {
        "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8", [token.headerName]: token.token,
      }, body: new URLSearchParams({ username: loginId, password }) }, async (response) => {
        if (response.status !== 204) throw failure(response, true);
      });
      // Authentication rotates the session and invalidates the pre-login CSRF token.
      await csrf();
      const value = await session();
      if (value === null) throw new AuthClientError("unauthenticated");
      return value;
    },
    async logout() {
      let token;
      try {
        token = await csrf();
      } catch (error) {
        // A password change can revoke the session before logout begins.
        if (!(error instanceof AuthClientError) || error.code !== "unauthenticated" || await session() !== null) throw error;
        return;
      }
      await request("/api/auth/logout", { method: "POST", headers: { [token.headerName]: token.token } }, async (response) => {
        if (response.status !== 204) throw failure(response);
      });
      // Logout is confirmed by the 204. Refresh failure must not undo that confirmation;
      // the next mutation always obtains a fresh token of its own.
      try { await csrf(); } catch { /* Already logged out; no stale token is retained. */ }
    },
  };
}
