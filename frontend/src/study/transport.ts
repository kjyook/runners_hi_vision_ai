import {
  validateStudySessionCommand, validateStudySessionCommandResult, validateStudySessionQuery, validateStudySessionReadResult,
  type StudySessionCommand, type StudySessionQuery, type StudySessionFailure,
} from "@runners-high/contracts";
import type { StudySessionTransport } from "../../lib/study/controller.ts";
import { CookieJsonError, createCookieJsonClient, securityCode, type CookieJsonOptions, type CookieJsonResponse } from "../shared/cookie-json.ts";

function securityFailure(response: CookieJsonResponse): StudySessionFailure | null {
  const code = securityCode(response);
  if (code === "unauthenticated" || code === "forbidden") return { status: "rejected", reason: "unauthorized" };
  if (code === "temporarily_unavailable") return { status: "retryable_error", reason: "dependency_failure" };
  if (code === "csrf_rejected") throw new CookieJsonError("csrf_rejected", 403);
  const body = response.body;
  if (response.status === 403 && body && typeof body === "object" && !Array.isArray(body)
    && Object.keys(body).length === 1 && "code" in body && typeof body.code === "string" && ["device_denied", "proof_required"].includes(body.code))
    return { status: "rejected", reason: "device_denied" };
  return null;
}
function expectedStatus(value: { status: string; reason?: string }): number {
  if (value.status === "conflict") return 409;
  if (value.status === "rejected") return value.reason === "invalid_payload" ? 400 : 403;
  return value.status === "retryable_error" ? 503 : 200;
}
export function createStudyCookieTransport(options: CookieJsonOptions = {}): StudySessionTransport {
  const client = createCookieJsonClient(options);
  async function send(path: string, body: StudySessionQuery | StudySessionCommand, signal: AbortSignal, command: boolean): Promise<unknown> {
    const input = command ? validateStudySessionCommand(body) : validateStudySessionQuery(body);
    if (!input.ok) return { status: "rejected", reason: "invalid_payload" };
    let response: CookieJsonResponse;
    try { response = await client.post(path, input.value, signal); }
    catch (error) {
      if (error instanceof CookieJsonError && ["unauthenticated", "forbidden"].includes(error.code)) return { status: "rejected", reason: "unauthorized" };
      if (error instanceof CookieJsonError && error.code === "temporarily_unavailable") return { status: "retryable_error", reason: "dependency_failure" };
      throw new CookieJsonError(error instanceof CookieJsonError ? error.code : "network_error");
    }
    const security = securityFailure(response); if (security) return security;
    const result = command ? validateStudySessionCommandResult(response.body) : validateStudySessionReadResult(response.body);
    if (!result.ok || !(response.status === expectedStatus(result.value)
      || (result.value.status === "rejected" && result.value.reason === "invalid_payload" && [413, 415].includes(response.status))))
      throw new CookieJsonError("invalid_response");
    return result.value;
  }
  return {
    read: (query, signal) => send("/api/study/session/read", query, signal, false),
    command: (command, signal) => send("/api/study/session/commands", command, signal, true),
  };
}
