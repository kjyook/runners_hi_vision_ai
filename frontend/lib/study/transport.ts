import type { StudySessionCommand, StudySessionQuery } from "@runners-high/contracts";
import type { StudySessionTransport } from "./controller";

export interface StudyFetchOptions {
  /** Must obtain the current provider credential; tokens are not stored by this adapter. */
  readonly getAccessToken: () => string | null | Promise<string | null>;
  readonly fetch?: typeof globalThis.fetch;
  readonly timeoutMs: number;
}

/** Same-origin relative routes only; bearer credentials never follow redirects or enter request bodies. */
export function createStudySessionTransport(options: StudyFetchOptions): StudySessionTransport {
  if (!Number.isSafeInteger(options.timeoutMs) || options.timeoutMs <= 0 || options.timeoutMs > 120_000)
    throw new RangeError("Invalid study request timeout");
  const fetcher = options.fetch ?? globalThis.fetch;
  async function send(path: string, body: StudySessionQuery | StudySessionCommand, signal: AbortSignal): Promise<unknown> {
    const request = new AbortController();
    const abort = () => request.abort();
    signal.addEventListener("abort", abort, { once: true });
    if (signal.aborted) request.abort();
    const timeout = globalThis.setTimeout(abort, options.timeoutMs);
    let rejectInterrupted: (reason: Error) => void = () => {};
    const interrupted = new Promise<never>((_resolve, reject) => { rejectInterrupted = reject; });
    const onInterrupted = () => rejectInterrupted(new Error("Study request interrupted"));
    request.signal.addEventListener("abort", onInterrupted, { once: true });
    if (request.signal.aborted) onInterrupted();
    try {
      const operation = async () => {
        const token = await options.getAccessToken();
        if (request.signal.aborted) throw new Error("Study request interrupted");
        if (typeof token !== "string" || token.length === 0 || token.length > 8192
          || /\s/.test(token) || [...token].some((character) => character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127))
          return { status: "rejected", reason: "unauthorized" };
        const response = await fetcher(path, { method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` },
          body: JSON.stringify(body), credentials: "omit", cache: "no-store", redirect: "error", signal: request.signal });
        if (request.signal.aborted) throw new Error("Study request interrupted");
        // Expected failure bodies share the wire union; a non-success HTTP response cannot acknowledge a write.
        const result: unknown = await response.json();
        if (!response.ok && result !== null && typeof result === "object" && "status" in result
          && ["ok", "applied", "duplicate"].includes(String(result.status))) throw new Error("Invalid study HTTP response");
        return result;
      };
      return await Promise.race([operation(), interrupted]);
    } catch {
      // Never pass through provider/fetch messages, which can contain request URLs or credentials.
      throw new Error("Study request failed");
    } finally {
      globalThis.clearTimeout(timeout);
      signal.removeEventListener("abort", abort);
      request.signal.removeEventListener("abort", onInterrupted);
    }
  }
  return {
    read: (query, signal) => send("/study/session/read", query, signal),
    command: (command, signal) => send("/study/session/commands", command, signal),
  };
}
