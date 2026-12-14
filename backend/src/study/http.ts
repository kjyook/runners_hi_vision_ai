import { Buffer } from "node:buffer";
import { TextDecoder } from "node:util";
import type { IncomingMessage, ServerResponse } from "node:http";
import type { StudySessionCommandResult, StudySessionReadResult } from "@runners-high/contracts";
import type { StudySessionService } from "./service.js";

export interface StudySessionHttpOptions {
  readonly maxJsonBytes: number;
  readonly maxConcurrentRequests: number;
  readonly requestTimeoutMs: number;
}
class BodyFailure extends Error {}
function credential(req: IncomingMessage): string | null {
  const value = req.headers.authorization;
  const count = req.rawHeaders.filter((_, i) => i % 2 === 0 && req.rawHeaders[i]!.toLowerCase() === "authorization").length;
  return count === 1 && typeof value === "string" && /^Bearer [\x21-\x7e]{1,4096}$/.test(value)
    ? value.slice(7) : null;
}
function jsonBody(req: IncomingMessage, maxBytes: number, timeoutMs: number): Promise<unknown> {
  return new Promise((resolve, reject) => {
    let size = 0, complete = false;
    const chunks: Buffer[] = [];
    const done = (error?: Error, value?: unknown) => {
      if (complete) return;
      complete = true; clearTimeout(timer);
      req.removeListener("data", data); req.removeListener("end", end);
      req.removeListener("error", aborted); req.removeListener("aborted", aborted);
      if (error) { req.resume(); reject(error); } else resolve(value);
    };
    const aborted = () => done(new BodyFailure());
    const data = (chunk: Buffer) => {
      size += chunk.length;
      if (size > maxBytes) done(new BodyFailure()); else chunks.push(chunk);
    };
    const end = () => {
      try { done(undefined, JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(Buffer.concat(chunks))) as unknown); }
      catch { done(new BodyFailure()); }
    };
    const timer = setTimeout(aborted, timeoutMs);
    req.on("data", data); req.once("end", end); req.once("error", aborted); req.once("aborted", aborted);
  });
}
function send(res: ServerResponse, code: number, value: unknown): void {
  if (res.destroyed || res.writableEnded) return;
  res.writeHead(code, { "content-type": "application/json; charset=utf-8", "cache-control": "private, no-store",
    "x-content-type-options": "nosniff" });
  res.end(JSON.stringify(value));
}
function status(result: StudySessionCommandResult | StudySessionReadResult): number {
  if (result.status === "conflict") return 409;
  if (result.status === "rejected") return result.reason === "invalid_payload" ? 400 : 403;
  return result.status === "retryable_error" ? 503 : 200;
}
/** Mounted only by a composition root with real authority ports. No fixture credentials/default DB here. */
export function createStudySessionHttpHandler(service: StudySessionService, options: StudySessionHttpOptions) {
  if (![options.maxJsonBytes, options.maxConcurrentRequests, options.requestTimeoutMs].every((n) => Number.isSafeInteger(n) && n > 0))
    throw new Error("Invalid study HTTP configuration");
  const settings = { ...options };
  let inFlight = 0;
  return async (req: IncomingMessage, res: ServerResponse): Promise<void> => {
    if (req.url !== "/study/session/read" && req.url !== "/study/session/commands") {
      send(res, 404, { error: "not_found" }); return;
    }
    if (req.method !== "POST") { res.setHeader("allow", "POST"); send(res, 405, { error: "method_not_allowed" }); return; }
    const token = credential(req);
    if (!token) { send(res, 401, { status: "rejected", reason: "unauthorized" }); return; }
    if (!/^application\/json(?:;\s*charset=utf-8)?$/i.test(req.headers["content-type"] ?? "")
      || (req.headers["content-encoding"] !== undefined && req.headers["content-encoding"] !== "identity")) {
      send(res, 415, { status: "rejected", reason: "invalid_payload" }); return;
    }
    if (inFlight >= settings.maxConcurrentRequests) {
      send(res, 503, { status: "retryable_error", reason: "dependency_failure" }); return;
    }
    const length = req.headers["content-length"];
    if (length !== undefined && (!/^\d+$/.test(length) || Number(length) > settings.maxJsonBytes)) {
      send(res, 413, { status: "rejected", reason: "invalid_payload" }); return;
    }
    inFlight += 1;
    const timeout = setTimeout(() => send(res, 503, { status: "retryable_error", reason: "dependency_failure" }), settings.requestTimeoutMs);
    try {
      const body = await jsonBody(req, settings.maxJsonBytes, settings.requestTimeoutMs);
      if (res.destroyed || res.writableEnded) return;
      const result = req.url === "/study/session/read" ? await service.read(body, token) : await service.command(body, token);
      send(res, status(result), result);
    } catch (error) {
      send(res, error instanceof BodyFailure ? 400 : 503, error instanceof BodyFailure
        ? { status: "rejected", reason: "invalid_payload" } : { status: "retryable_error", reason: "dependency_failure" });
    } finally { clearTimeout(timeout); inFlight -= 1; }
  };
}
