import {
  validateStudyEndAdmission, validateStudySessionCommand, validateStudySessionCommandResult,
  validateStudySessionQuery, validateStudySessionReadResult,
  type StudyEndAdmission, type StudySessionCommandResult, type StudySessionReadResult,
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
const endRetryDelays = [150, 350, 750, 1_500, 3_000, 5_000];
const endReceiptDelays = [300, 700, 1_200, 2_000, 3_000, 4_500, 6_000];
const endReceiptTimeoutMs = 30_000;
const endPath = "/api/study/session/end";
const unavailable = { status: "retryable_error", reason: "dependency_failure" } as const;

function retryDelay(delay: number): number {
  return delay + Math.floor(Math.random() * Math.max(120, Math.floor(delay / 3)));
}

function waitForRetry(delay: number, signal: AbortSignal): Promise<void> {
  if (signal.aborted) return Promise.reject(new CookieJsonError("aborted"));
  return new Promise((resolve, reject) => {
    const cancelled = () => {
      clearTimeout(timer);
      reject(new CookieJsonError("aborted"));
    };
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", cancelled);
      resolve();
    }, delay);
    signal.addEventListener("abort", cancelled, {once: true});
  });
}

export function createStudyCookieTransport(options: CookieJsonOptions = {}): StudySessionTransport {
  const client = createCookieJsonClient(options);
  async function send(path: string, body: StudySessionQuery | StudySessionCommand, signal: AbortSignal,
    operation: "read" | "command" | "end"): Promise<StudySessionReadResult | StudySessionCommandResult | StudyEndAdmission> {
    const input = operation === "read" ? validateStudySessionQuery(body) : validateStudySessionCommand(body);
    if (!input.ok) return { status: "rejected", reason: "invalid_payload" };
    let response: CookieJsonResponse;
    try { response = await client.post(path, input.value, signal); }
    catch (error) {
      if (error instanceof CookieJsonError && ["unauthenticated", "forbidden"].includes(error.code)) return { status: "rejected", reason: "unauthorized" };
      if (error instanceof CookieJsonError && error.code === "temporarily_unavailable") return { status: "retryable_error", reason: "dependency_failure" };
      throw new CookieJsonError(error instanceof CookieJsonError ? error.code : "network_error");
    }
    const security = securityFailure(response); if (security) return security;
    if (response.status === 202 && operation === "end") {
      const admission = validateStudyEndAdmission(response.body);
      if (!admission.ok || !("commandId" in body) || admission.value.commandId !== body.commandId)
        throw new CookieJsonError("invalid_response");
      return admission.value;
    }
    const result = operation === "read" ? validateStudySessionReadResult(response.body) : validateStudySessionCommandResult(response.body);
    if (!result.ok || !(response.status === expectedStatus(result.value)
      || (result.value.status === "rejected" && result.value.reason === "invalid_payload" && [413, 415].includes(response.status))))
      throw new CookieJsonError("invalid_response");
    if (operation === "end" && (result.value.status === "applied" || result.value.status === "duplicate")
      && (!("commandId" in body) || result.value.commandId !== body.commandId)) throw new CookieJsonError("invalid_response");
    return result.value;
  }

  async function waitForEndReceipt(command: StudySessionCommand, signal: AbortSignal) {
    const deadline = AbortSignal.timeout(endReceiptTimeoutMs);
    const pollSignal = AbortSignal.any([signal, deadline]);
    for (const delay of endReceiptDelays) {
      try {
        await waitForRetry(retryDelay(delay), pollSignal);
        const response = await send(`${endPath}/receipt`, command, pollSignal, "end");
        if (response.status !== "queued" && response.status !== "retryable_error") return response;
      } catch (error) {
        if (signal.aborted) throw new CookieJsonError("aborted");
        if (deadline.aborted) return unavailable;
        if (!(error instanceof CookieJsonError && ["timeout", "network_error"].includes(error.code))) throw error;
      }
    }
    return unavailable;
  }

  return {
    read: (query, signal) => send("/api/study/session/read", query, signal, "read"),
    async command(command, signal) {
      if (command.kind !== "end") return send("/api/study/session/commands", command, signal, "command");
      const checked = validateStudySessionCommand(command);
      if (!checked.ok) return {status: "rejected", reason: "invalid_payload"};
      // Before acceptance only, retry the same command. Afterwards read its receipt.
      let response = await send(endPath, checked.value, signal, "end");
      for (const delay of endRetryDelays) {
        if (response.status !== "retryable_error") break;
        await waitForRetry(retryDelay(delay), signal);
        response = await send(endPath, checked.value, signal, "end");
      }
      return response.status === "queued" ? waitForEndReceipt(checked.value, signal) : response;
    },
  };
}
