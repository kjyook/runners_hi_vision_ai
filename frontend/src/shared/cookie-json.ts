import { parseLoginCsrf } from "@runners-high/contracts";

export class CookieJsonError extends Error {
  constructor(readonly code: string, readonly status: number | null = null) {
    super(code); this.name = "CookieJsonError";
  }
}
export interface CookieJsonResponse { readonly status: number; readonly body: unknown; readonly location?: string }
export interface CookieJsonClient {
  get(path: string, signal?: AbortSignal): Promise<CookieJsonResponse>;
  post(path: string, body: unknown, signal?: AbortSignal): Promise<CookieJsonResponse>;
  postBytes(path: string, body: Blob, headers: HeadersInit, signal?: AbortSignal): Promise<CookieJsonResponse>;
  cancelPending(): void;
}
export interface CookieJsonOptions {
  readonly fetch?: typeof fetch;
  readonly timeoutMs?: number;
  readonly maxResponseBytes?: number;
}
const securityStatuses: Readonly<Record<string, number>> = {
  unauthenticated: 401, csrf_rejected: 403, forbidden: 403, temporarily_unavailable: 503,
};
export function securityCode(response: CookieJsonResponse): string | null {
  const body = response.body;
  if (typeof body !== "object" || body === null || Array.isArray(body)
    || Object.keys(body).length !== 1 || !("code" in body) || typeof body.code !== "string") return null;
  return securityStatuses[body.code] === response.status ? body.code : null;
}

/** Private same-origin requests; one deadline includes CSRF acquisition and the response stream. */
export function createCookieJsonClient(options: CookieJsonOptions = {}): CookieJsonClient {
  const fetcher = options.fetch ?? globalThis.fetch.bind(globalThis);
  const timeout = options.timeoutMs ?? 15_000;
  const maxBytes = options.maxResponseBytes ?? 65_536;
  if (!Number.isSafeInteger(timeout) || timeout < 1 || timeout > 120_000
    || !Number.isSafeInteger(maxBytes) || maxBytes < 1 || maxBytes > 2 * 1024 * 1024)
    throw new CookieJsonError("invalid_input");
  const pending = new Set<AbortController>(); let generation = 0;
  async function operation(path: string, body: unknown, mutate: boolean, signal?: AbortSignal, binary?: { body: Blob; headers: HeadersInit }): Promise<CookieJsonResponse> {
    if (!/^\/api\/[A-Za-z0-9_/?=&%-]+$/.test(path) || signal?.aborted) throw new CookieJsonError(signal?.aborted ? "aborted" : "invalid_input");
    // Serialize before awaiting CSRF so caller mutations cannot change a pending command.
    let serialized: BodyInit | undefined;
    let binaryHeaders: Headers | undefined;
    try {
      serialized = binary ? binary.body : mutate ? JSON.stringify(body) : undefined;
      if (binary) binaryHeaders = new Headers(binary.headers);
    }
    catch { throw new CookieJsonError("invalid_input"); }
    const epoch = generation; const abort = new AbortController(); pending.add(abort);
    let expired = false; let rejectInterrupted: (error: Error) => void = () => {};
    const interruption = new Promise<never>((_, reject) => { rejectInterrupted = reject; });
    const interrupted = () => rejectInterrupted(new CookieJsonError(expired ? "timeout" : "aborted"));
    abort.signal.addEventListener("abort", interrupted, { once: true });
    const cancel = () => abort.abort(); signal?.addEventListener("abort", cancel, { once: true });
    const timer = setTimeout(() => { expired = true; abort.abort(); }, timeout);
    const current = () => { if (abort.signal.aborted || epoch !== generation || signal?.aborted) throw new CookieJsonError(expired ? "timeout" : "aborted"); };
    async function receive(url: string, init: RequestInit): Promise<CookieJsonResponse> {
      current();
      const response = await fetcher(url, { ...init, signal: abort.signal, credentials: "same-origin", mode: "same-origin", cache: "no-store", redirect: "error" });
      current();
      if (!/^application\/json(?:\s*;|$)/i.test(response.headers.get("Content-Type") ?? "") || !response.body)
        throw new CookieJsonError("invalid_response", response.status);
      const reader = response.body.getReader(); const chunks: Uint8Array[] = []; let bytes = 0;
      const cancelReader = () => { void reader.cancel().catch(() => {}); };
      abort.signal.addEventListener("abort", cancelReader, { once: true });
      try {
        for (;;) {
          current(); const chunk = await reader.read(); current(); if (chunk.done) break;
          bytes += chunk.value.byteLength;
          if (bytes > maxBytes) { await reader.cancel(); throw new CookieJsonError("invalid_response"); }
          chunks.push(chunk.value);
        }
        const data = new Uint8Array(bytes); let offset = 0;
        for (const chunk of chunks) { data.set(chunk, offset); offset += chunk.byteLength; }
        let value: unknown;
        try { value = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(data)); }
        catch { throw new CookieJsonError("invalid_response"); }
        const location = response.headers.get("Location");
        return location === null ? { status: response.status, body: value } : { status: response.status, body: value, location };
      } finally { abort.signal.removeEventListener("abort", cancelReader); reader.releaseLock(); }
    }
    const run = async () => {
      let headers: HeadersInit | undefined;
      if (mutate) {
        const csrf = await receive("/api/auth/csrf", { method: "GET" }); current();
        if (csrf.status !== 200) throw new CookieJsonError(securityCode(csrf) ?? "invalid_response", csrf.status);
        const token = parseLoginCsrf(csrf.body); if (!token) throw new CookieJsonError("invalid_response");
        if (binary && binaryHeaders) {
          binaryHeaders.set("Content-Type", binary.body.type);
          binaryHeaders.set(token.headerName, token.token);
          headers = binaryHeaders;
        } else {
          headers = { "Content-Type": "application/json", [token.headerName]: token.token };
        }
      }
      current();
      const response = await receive(path, mutate ? { method: "POST", headers, body: serialized } : { method: "GET" });
      current(); return response;
    };
    try { return await Promise.race([run(), interruption]); }
    catch (error) {
      if (error instanceof CookieJsonError) throw error;
      throw new CookieJsonError(abort.signal.aborted ? expired ? "timeout" : "aborted" : "network_error");
    } finally {
      clearTimeout(timer); pending.delete(abort); signal?.removeEventListener("abort", cancel);
      abort.signal.removeEventListener("abort", interrupted);
    }
  }
  return {
    get: (path, signal) => operation(path, undefined, false, signal),
    post: (path, body, signal) => operation(path, body, true, signal),
    postBytes: (path, body, headers, signal) => operation(path, undefined, true, signal, { body, headers }),
    cancelPending() { generation++; for (const request of pending) request.abort(); },
  };
}
