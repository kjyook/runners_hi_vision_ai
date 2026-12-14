import type { IncomingMessage, ServerResponse } from "node:http";
import type { EvidenceFailure, EvidenceService } from "./service.js";

export interface EvidenceHttpOptions {
  readonly maxJsonBytes: number;
  readonly maxConcurrentUploads: number;
  readonly requestTimeoutMs: number;
}
/**
 * Composable HTTP adapter, disabled until explicitly mounted with a configured service.
 * Bearer credentials are verified by service.access.resolve, never decoded into caller-supplied roles.
 * No service-job endpoint, public file URL, CORS wildcard or implicit cookie authentication.
 */
export function createEvidenceHttpHandler(service: EvidenceService, options: EvidenceHttpOptions):
  (request: IncomingMessage, response: ServerResponse) => Promise<void> {
  if (![options.maxJsonBytes, options.maxConcurrentUploads, options.requestTimeoutMs].every((v) => Number.isSafeInteger(v) && v > 0))
    throw new Error("Explicit evidence HTTP limits required");
  const limits = { ...options };
  let uploads = 0;
  const json = (response: ServerResponse, status: number, payload: unknown): void => {
    if (response.destroyed || response.writableEnded) return;
    response.writeHead(status, { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "private, no-store",
      "X-Content-Type-Options": "nosniff", "Connection": "close" });
    response.end(JSON.stringify(payload));
  };
  const failure = (response: ServerResponse, result: EvidenceFailure): void => {
    const status = result.status === "retryable_error" ? 503 : result.status === "conflict" ? 409
      : result.status === "unavailable" ? (result.reason.includes("expired") ? 410 : 404)
      : result.reason.startsWith("invalid_") ? 400 : 403;
    json(response, status, result);
  };
  const body = async (request: IncomingMessage): Promise<unknown> => {
    if (request.headers["content-type"] !== "application/json") throw new Error("invalid_json_type");
    let size = 0;
    const chunks: Buffer[] = [];
    for await (const chunk of request) {
      const bytes = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk as string);
      size += bytes.length;
      if (size > limits.maxJsonBytes) throw new Error("json_too_large");
      chunks.push(bytes);
    }
    return JSON.parse(Buffer.concat(chunks).toString("utf8")) as unknown;
  };
  return async (request, response) => {
    request.setTimeout(limits.requestTimeoutMs, () => request.destroy());
    try {
      const authorization = request.headers.authorization;
      if (typeof authorization !== "string" || !/^Bearer [^\s]+$/.test(authorization)) {
        json(response, 401, { status: "rejected", reason: "unauthenticated" }); return;
      }
      const credential = authorization.slice(7);
      const url = new URL(request.url ?? "/", "http://local.invalid");
      const path = url.pathname;
      if (request.method === "PUT" && /^\/evidence\/uploads\/[^/]+$/.test(path)) {
        if (uploads >= limits.maxConcurrentUploads) { json(response, 429, { status: "retryable_error", reason: "transfer_capacity" }); return; }
        const keys = [...url.searchParams.keys()];
        if (keys.length !== 3 || new Set(keys).size !== 3 || !keys.every((key) => ["facilityId", "studentId", "deviceId"].includes(key))) {
          json(response, 400, { status: "rejected", reason: "invalid_scope" }); return;
        }
        if (!["image/jpeg", "image/png", "image/webp"].includes(request.headers["content-type"] ?? "")) {
          json(response, 415, { status: "rejected", reason: "invalid_image_type" }); return;
        }
        uploads++;
        try {
          const result = await service.upload(Object.fromEntries(url.searchParams), path.split("/")[3]!, request, credential);
          if (result.status !== "ok") failure(response, result); else json(response, 200, { status: "stored", ...result.value });
        } finally { uploads--; }
        return;
      }
      if (url.search !== "" || request.method !== "POST") { json(response, 404, { status: "rejected", reason: "route_unavailable" }); return; }
      if (!["/evidence/local", "/evidence/requests", "/evidence/poll"].includes(path) && !/^\/evidence\/assets\/[^/]+$/.test(path)) {
        json(response, 404, { status: "rejected", reason: "route_unavailable" }); return;
      }
      const input = await body(request);
      if (path.startsWith("/evidence/assets/")) {
        const result = await service.read(input, path.split("/")[3]!, credential);
        if (result.status !== "ok") { failure(response, result); return; }
        response.writeHead(200, { "Content-Type": result.value.mimeType, "Content-Length": result.value.byteSize,
          "Cache-Control": "private, no-store", "X-Content-Type-Options": "nosniff", "Content-Disposition": "inline", "Connection": "close" });
        response.end(result.value.body);
        return;
      }
      const result = path === "/evidence/local" ? await service.registerLocal(input, credential)
        : path === "/evidence/requests" ? await service.createForTeacher(input, credential) : await service.poll(input, credential);
      if (result.status !== "ok") failure(response, result); else json(response, 200, result);
    } catch {
      json(response, 400, { status: "rejected", reason: "invalid_request" });
    }
  };
}
