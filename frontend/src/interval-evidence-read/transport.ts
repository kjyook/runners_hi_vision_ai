import {
  canonicalStudyInterval, TEACHER_INTERVAL_EVIDENCE_PROOF_HEADER,
  validateTeacherIntervalEvidenceTarget, validateTeacherIntervalEvidenceList, validateTeacherIntervalEvidenceRef,
  teacherIntervalEvidenceListPath, teacherIntervalEvidenceAssetPath,
  validateReportIntervalEvidenceTarget, validateReportIntervalEvidenceList, reportIntervalEvidenceListPath, reportIntervalEvidenceAssetPath,
  type ReportIntervalEvidenceTarget,
  type ServiceValidation, type TeacherIntervalEvidenceTarget, type TeacherIntervalEvidenceRef,
} from "@runners-high/contracts";
import type { IntervalEvidenceSource, IntervalEvidenceFailure } from "./source.ts";

export const INTERVAL_EVIDENCE_METADATA_MAX_BYTES = 65_536;
export const INTERVAL_EVIDENCE_IMAGE_MAX_BYTES = 16_777_216;
export interface IntervalEvidenceReadOptions {
  /** Live account/session/permission generation. Null means no current reader. */
  readonly currentCaller: () => string | null;
  readonly fetcher?: typeof fetch;
  readonly now?: () => number;
  readonly monotonicNow?: () => number;
  readonly timeoutMs?: number;
  readonly maxImageBytes?: number;
}
export interface IntervalEvidenceCodec<Target> {
  target(input: unknown): ServiceValidation<Target>;
  list(input: unknown): ServiceValidation<{ readonly schemaVersion: 1; readonly status: "available";
    readonly target: Target; readonly directoryVersion: string; readonly refs: readonly TeacherIntervalEvidenceRef[] }>;
  listPath(target: Target): string;
  assetPath(target: Target, ref: TeacherIntervalEvidenceRef): string;
}
const same = (a: unknown, b: unknown) => canonicalStudyInterval(a) === canonicalStudyInterval(b);
const directory = (v: string | null): v is string => v !== null && /^directory-v[1-9][0-9]{0,15}$/.test(v) && Number.isSafeInteger(Number(v.slice(11)));
class ReadError extends Error { constructor(readonly status: IntervalEvidenceFailure["status"]) { super(status); } }
function safePath(path: string): string {
  // Paths come only from shared validated builders. Never follow server-provided URLs or redirects.
  if (!/^\/api\/[A-Za-z0-9_/?=&%.-]+$/.test(path) || path.includes("//") || /(?:^|\/)\.{1,2}(?:\/|$|\?)/.test(path)) throw new ReadError("invalid_request");
  return path;
}
function protectedResponse(response: Response): boolean {
  const cache = (response.headers.get("Cache-Control") ?? "").toLowerCase().split(",").map(s => s.trim());
  return cache.includes("private") && cache.includes("no-store")
    && response.headers.get("X-Content-Type-Options")?.toLowerCase() === "nosniff"
    && response.headers.get("Cross-Origin-Resource-Policy")?.toLowerCase() === "same-origin";
}
function status(response: Response): void {
  if (response.status === 200) return;
  if (response.status === 401 || response.status === 403) throw new ReadError("forbidden");
  if (response.status === 400) throw new ReadError("invalid_request");
  if (response.status === 404) throw new ReadError("unavailable");
  if (response.status === 410) throw new ReadError("expired");
  throw new ReadError("retryable_error");
}
/** One deadline covers fetch, streamed bytes and hash verification, including abort-ignoring adapters. */
export function createIntervalEvidenceSource<Target>(codec: IntervalEvidenceCodec<Target>, options: IntervalEvidenceReadOptions): IntervalEvidenceSource<Target> {
  const fetcher = options.fetcher ?? globalThis.fetch.bind(globalThis), now = options.now ?? Date.now;
  const monotonicNow = options.monotonicNow ?? (() => globalThis.performance.now());
  const timeoutMs = options.timeoutMs ?? 15_000, maxImageBytes = options.maxImageBytes ?? INTERVAL_EVIDENCE_IMAGE_MAX_BYTES;
  if (!Number.isSafeInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 120_000
    || !Number.isSafeInteger(maxImageBytes) || maxImageBytes < 1 || maxImageBytes > INTERVAL_EVIDENCE_IMAGE_MAX_BYTES) throw new Error("invalid_evidence_read_options");
  const pending = new Set<AbortController>(); let epoch = 0;
  async function operation<T>(signal: AbortSignal, run: (get: (path: string) => Promise<Response>, bytes: (r: Response, max: number) => Promise<Uint8Array>, current: () => void) => Promise<T>): Promise<T | IntervalEvidenceFailure> {
    const caller = options.currentCaller();
    if (signal.aborted) return { status: "cancelled" };
    if (caller === null || caller.length === 0) return { status: "forbidden" };
    const version = epoch, abort = new AbortController(), responses = new Set<Response>(); pending.add(abort);
    let timedOut = false, rejectInterrupt: (e: Error) => void = () => {};
    const interruption = new Promise<never>((_, reject) => { rejectInterrupt = reject; });
    const interrupted = () => rejectInterrupt(new ReadError(timedOut ? "retryable_error" : "cancelled"));
    abort.signal.addEventListener("abort", interrupted, { once: true });
    const cancel = () => abort.abort(); signal.addEventListener("abort", cancel, { once: true });
    const timer = globalThis.setTimeout(() => { timedOut = true; abort.abort(); }, timeoutMs);
    const current = () => {
      if (abort.signal.aborted || signal.aborted || version !== epoch) throw new ReadError(timedOut ? "retryable_error" : "cancelled");
      if (options.currentCaller() !== caller) throw new ReadError("cancelled");
    };
    const get = async (path: string) => {
      current(); const response = await fetcher(safePath(path), { method: "GET", credentials: "same-origin", mode: "same-origin",
        cache: "no-store", redirect: "error", signal: abort.signal });
      responses.add(response);
      try { current(); status(response); if (!protectedResponse(response)) throw new ReadError("retryable_error"); }
      catch (error) { void response.body?.cancel().catch(() => {}); throw error; }
      return response;
    };
    const bytes = async (response: Response, max: number): Promise<Uint8Array> => {
      const declared = response.headers.get("Content-Length");
      if (declared !== null && (!/^[0-9]+$/.test(declared) || !Number.isSafeInteger(Number(declared)) || Number(declared) < 1 || Number(declared) > max)) {
        void response.body?.cancel().catch(() => {}); throw new ReadError("retryable_error");
      }
      const reader = response.body?.getReader(); if (!reader) throw new ReadError("retryable_error");
      const chunks: Uint8Array[] = []; let count = 0;
      const cancelReader = () => { void reader.cancel().catch(() => {}); };
      abort.signal.addEventListener("abort", cancelReader, { once: true });
      try {
        for (;;) { current(); const chunk = await reader.read(); current(); if (chunk.done) break;
          count += chunk.value.byteLength; if (count > max) { cancelReader(); throw new ReadError("retryable_error"); } chunks.push(chunk.value); }
        if (count === 0 || declared !== null && count !== Number(declared)) throw new ReadError("retryable_error");
        const value = new Uint8Array(count); let offset = 0; for (const chunk of chunks) { value.set(chunk, offset); offset += chunk.byteLength; } return value;
      } finally { abort.signal.removeEventListener("abort", cancelReader); reader.releaseLock(); }
    };
    try { return await Promise.race([run(get, bytes, current), interruption]); }
    catch (error) { return { status: error instanceof ReadError ? error.status : "retryable_error" }; }
    finally { globalThis.clearTimeout(timer); pending.delete(abort); signal.removeEventListener("abort", cancel); abort.signal.removeEventListener("abort", interrupted);
      abort.abort(); for (const response of responses) if (!response.body?.locked) void response.body?.cancel().catch(() => {}); }
  }
  return {
    list(input, signal) {
      const checked = codec.target(input); if (!checked.ok) return Promise.resolve({ status: "invalid_request" }); const target = checked.value;
      return operation(signal, async (get, bytes, current) => {
        const response = await get(codec.listPath(target));
        if (!/^application\/json(?:\s*;|$)/i.test(response.headers.get("Content-Type") ?? "")) throw new ReadError("retryable_error");
        const data = await bytes(response, INTERVAL_EVIDENCE_METADATA_MAX_BYTES);
        let raw: unknown; try { raw = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(data)); } catch { throw new ReadError("retryable_error"); }
        const result = codec.list(raw), proof = response.headers.get(TEACHER_INTERVAL_EVIDENCE_PROOF_HEADER); current();
        if (!result.ok || !directory(proof) || proof !== result.value.directoryVersion || !same(target, result.value.target)) throw new ReadError("retryable_error");
        return { status: "available" as const, target: result.value.target, directoryVersion: proof, refs: result.value.refs };
      });
    },
    read(input, inputRef, expectedVersion, signal) {
      const checked = codec.target(input), selected = validateTeacherIntervalEvidenceRef(inputRef);
      if (!checked.ok || !selected.ok || !directory(expectedVersion)) return Promise.resolve({ status: "invalid_request" });
      const target = checked.value, ref = selected.value;
      return operation(signal, async (get, bytes, current) => {
        const startedAt = now(), startedMono = monotonicNow(), expiresAt = Date.parse(ref.expiresAt);
        if (!Number.isFinite(startedAt) || !Number.isFinite(startedMono) || startedAt >= expiresAt) throw new ReadError("expired");
        const deadline = startedMono + (expiresAt - startedAt);
        const response = await get(codec.assetPath(target, ref));
        const proof = response.headers.get(TEACHER_INTERVAL_EVIDENCE_PROOF_HEADER);
        if (!directory(proof)) throw new ReadError("retryable_error");
        if (proof !== expectedVersion) throw new ReadError("scope_changed");
        const mime = response.headers.get("Content-Type") ?? "";
        if (!["image/jpeg", "image/png", "image/webp"].includes(mime)) throw new ReadError("retryable_error");
        const data = await bytes(response, maxImageBytes);
        const hash = Array.from(new Uint8Array(await globalThis.crypto.subtle.digest("SHA-256", new Uint8Array(data))), n => n.toString(16).padStart(2, "0")).join(""); current();
        if (!Number.isFinite(now()) || now() >= expiresAt || !Number.isFinite(monotonicNow()) || monotonicNow() >= deadline) throw new ReadError("expired");
        if (hash !== ref.contentHash) throw new ReadError("retryable_error");
        return { status: "available" as const, blob: new Blob([new Uint8Array(data)], { type: mime }) };
      });
    },
    cancelPending() { epoch++; for (const abort of pending) abort.abort(); pending.clear(); },
  };
}
export function createTeacherIntervalEvidenceSource(options: IntervalEvidenceReadOptions): IntervalEvidenceSource<TeacherIntervalEvidenceTarget> {
  return createIntervalEvidenceSource({ target: validateTeacherIntervalEvidenceTarget, list: validateTeacherIntervalEvidenceList,
    listPath: teacherIntervalEvidenceListPath, assetPath: teacherIntervalEvidenceAssetPath }, options);
}

export function createReportIntervalEvidenceSource(options: IntervalEvidenceReadOptions): IntervalEvidenceSource<ReportIntervalEvidenceTarget> {
  return createIntervalEvidenceSource({ target: validateReportIntervalEvidenceTarget, list: validateReportIntervalEvidenceList,
    listPath: reportIntervalEvidenceListPath, assetPath: reportIntervalEvidenceAssetPath }, options);
}
