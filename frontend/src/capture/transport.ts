import {
  validateCaptureStreamIssueRequest, validateCaptureStreamIssueResult,
  validateCaptureClockProbeRequest, validateCaptureClockProbeResult,
  validateCaptureClockCommitRequest, validateCaptureClockCommitResult,
  validateCaptureSubmission, validateCaptureIntakeResult,
  validateObservationEnvelope, validateObservationIntakeResult,
  validateCapturePlanEventSubmission, validateCapturePlanEventResult,
  type CaptureStreamIssueRequest, type CaptureStreamIssueResult,
  type CaptureClockProbeRequest, type CaptureClockProbeResult,
  type CaptureClockCommitRequest, type CaptureClockCommitResult,
  type CaptureSubmission, type CaptureIntakeResult,
  type ObservationEnvelope, type ObservationIntakeResult, type ServiceValidation,
  type CapturePlanEventSubmission, type CapturePlanEventResult,
} from "@runners-high/contracts";
import {
  CookieJsonError, createCookieJsonClient, securityCode,
  type CookieJsonOptions, type CookieJsonResponse,
} from "../shared/cookie-json.ts";

export interface CaptureApiTransport {
  issue(request: CaptureStreamIssueRequest, signal: AbortSignal): Promise<CaptureStreamIssueResult>;
  probe(request: CaptureClockProbeRequest, signal: AbortSignal): Promise<CaptureClockProbeResult>;
  commit(request: CaptureClockCommitRequest, signal: AbortSignal): Promise<CaptureClockCommitResult>;
  capture(request: CaptureSubmission, signal: AbortSignal): Promise<CaptureIntakeResult>;
  analysis(request: ObservationEnvelope, signal: AbortSignal): Promise<ObservationIntakeResult>;
  plan?(request: CapturePlanEventSubmission, signal: AbortSignal): Promise<CapturePlanEventResult>;
  cancelPending(): void;
}
type CommonFailure = { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" };
type Result = { readonly status: string; readonly reason?: string };

/** Snapshot only JSON data descriptors; validation must never hide private fields or invoke accessors. */
export function captureJsonSnapshot(value: unknown, ancestors = new Set<object>(), depth = 0): unknown {
  if (value === null || typeof value === "string" || typeof value === "boolean") return value;
  if (typeof value === "number") {
    if (!Number.isFinite(value)) throw new CookieJsonError("invalid_input");
    return value;
  }
  if (typeof value !== "object" || depth > 64 || ancestors.has(value)) throw new CookieJsonError("invalid_input");
  const prototype = Object.getPrototypeOf(value);
  if (Array.isArray(value) ? prototype !== Array.prototype : prototype !== Object.prototype && prototype !== null)
    throw new CookieJsonError("invalid_input");
  ancestors.add(value);
  try {
    const keys = Reflect.ownKeys(value);
    if (Array.isArray(value)) {
      if (keys.length !== value.length + 1 || keys.some(key => key !== "length"
        && (typeof key !== "string" || !/^(0|[1-9][0-9]*)$/.test(key)))) throw new CookieJsonError("invalid_input");
      const result: unknown[] = [];
      for (let index = 0; index < value.length; index++) {
        const descriptor = Object.getOwnPropertyDescriptor(value, String(index));
        if (!descriptor?.enumerable || !("value" in descriptor)) throw new CookieJsonError("invalid_input");
        result.push(captureJsonSnapshot(descriptor.value, ancestors, depth + 1));
      }
      return Object.freeze(result);
    }
    const result: Record<string, unknown> = {};
    for (const key of keys) {
      if (typeof key !== "string") throw new CookieJsonError("invalid_input");
      const descriptor = Object.getOwnPropertyDescriptor(value, key);
      if (!descriptor?.enumerable || !("value" in descriptor)) throw new CookieJsonError("invalid_input");
      Object.defineProperty(result, key, { value: captureJsonSnapshot(descriptor.value, ancestors, depth + 1), enumerable: true });
    }
    return Object.freeze(result);
  } finally { ancestors.delete(value); }
}
function stable(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(stable).join(",")}]`;
  if (value !== null && typeof value === "object") {
    const record = value as Record<string, unknown>;
    return `{${Object.keys(record).sort().map(key => `${JSON.stringify(key)}:${stable(record[key])}`).join(",")}}`;
  }
  return JSON.stringify(value);
}
function equal(a: unknown, b: unknown): boolean { return stable(a) === stable(b); }
function withoutObservationId(value: object): Record<string, unknown> {
  return Object.fromEntries(Object.entries(value).filter(([key]) => key !== "observationId"));
}
export function captureReceiptMatches(request: CaptureSubmission, result: CaptureIntakeResult): boolean {
  return (result.status === "accepted" || result.status === "duplicate") && equal(request, result.record.submission);
}
export function analysisReceiptMatches(request: ObservationEnvelope, result: ObservationIntakeResult): boolean {
  return (result.status === "accepted" || result.status === "duplicate") && equal(request.scope, result.record.scope)
    && equal(withoutObservationId(request.submission), withoutObservationId(result.record.revision.submission))
    && (result.status === "duplicate" || request.submission.observationId === result.record.revision.submission.observationId);
}
export function planReceiptMatches(request: CapturePlanEventSubmission, result: CapturePlanEventResult): boolean {
  if (result.status !== "accepted" && result.status !== "duplicate") return false;
  const receipt = result.receipt;
  return receipt.planId === request.planId && receipt.kind === request.kind
    && (receipt.verification === "unverified" || (!!request.policyReceiptId && !!request.reading?.clockSyncId
      && receipt.occurredAt === request.reading.capturedAt));
}
function security(response: CookieJsonResponse): CommonFailure | null {
  const code = securityCode(response);
  if (code === "unauthenticated" || code === "forbidden") return { status: "rejected", reason: "unauthorized" };
  if (code === "temporarily_unavailable") return { status: "retryable_error", reason: "dependency_failure" };
  if (code === "csrf_rejected") throw new CookieJsonError(code, response.status);
  return null;
}
function expectedStatus(result: Result, metadata: boolean): number {
  if (result.status === "conflict") return 409;
  if (result.status === "retryable_error") return 503;
  if (result.status === "rejected") return result.reason === "invalid_payload" || result.reason === "invalid_measurement" ? 400 : 403;
  return metadata && result.status === "accepted" ? 201 : 200;
}

/** Exact wire and receipt matching only. The coordinator/outbox owns identity-bound retries. */
export function createCaptureCookieTransport(options: CookieJsonOptions = {}): CaptureApiTransport {
  const client = createCookieJsonClient(options);
  let generation = 0;
  async function send<I, R extends Result>(path: string, supplied: I, signal: AbortSignal,
    inputValidator: (input: unknown) => ServiceValidation<I>, resultValidator: (input: unknown) => ServiceValidation<R>,
    matches: (input: I, result: R) => boolean, metadata = false): Promise<R> {
    let checked: ServiceValidation<I>;
    try { checked = inputValidator(captureJsonSnapshot(supplied)); }
    catch { return Object.freeze({ status: "rejected", reason: "invalid_payload" }) as R; }
    if (!checked.ok) return Object.freeze({ status: "rejected", reason: "invalid_payload" }) as R;
    const input = captureJsonSnapshot(checked.value) as I;
    const epoch = generation;
    let response: CookieJsonResponse;
    try { response = await client.post(path, input, signal); }
    catch (error) {
      if (epoch !== generation || signal.aborted) throw new CookieJsonError("aborted");
      if (error instanceof CookieJsonError && ["unauthenticated", "forbidden"].includes(error.code))
        return Object.freeze({ status: "rejected", reason: "unauthorized" }) as R;
      if (error instanceof CookieJsonError && error.code === "temporarily_unavailable")
        return Object.freeze({ status: "retryable_error", reason: "dependency_failure" }) as R;
      throw new CookieJsonError(error instanceof CookieJsonError ? error.code : "network_error",
        error instanceof CookieJsonError ? error.status : null);
    }
    if (epoch !== generation || signal.aborted) throw new CookieJsonError("aborted");
    const denied = security(response); if (denied) return Object.freeze(denied) as R;
    const result = resultValidator(response.body);
    if (!result.ok || !(response.status === expectedStatus(result.value, metadata)
      || (result.value.status === "rejected" && result.value.reason === "invalid_payload" && [413, 415].includes(response.status)))
      || !matches(input, result.value)) throw new CookieJsonError("invalid_response");
    return captureJsonSnapshot(result.value) as R;
  }
  return {
    issue: (input, signal) => send("/api/observations/capture-streams", input, signal,
      validateCaptureStreamIssueRequest, validateCaptureStreamIssueResult, (request, result) => {
        if (result.status !== "issued" && result.status !== "duplicate") return true;
        return result.requestId === request.requestId && ["facilityId", "studentId", "deviceId", "sessionId", "sessionRevision", "clientInstanceId"]
          .every(key => equal(result.binding[key as keyof typeof result.binding], request[key as keyof typeof request]));
      }),
    probe: (input, signal) => send("/api/observations/clock/probe", input, signal,
      validateCaptureClockProbeRequest, validateCaptureClockProbeResult, (request, result) => {
        if (result.status !== "issued" && result.status !== "duplicate") return true;
        return result.challenge.requestId === request.requestId && result.challenge.captureStreamId === request.captureStreamId
          && result.challenge.clientClockGeneration === request.clientClockGeneration;
      }),
    commit: (input, signal) => send("/api/observations/clock/commit", input, signal,
      validateCaptureClockCommitRequest, validateCaptureClockCommitResult, (request, result) => {
        if (result.status !== "recorded" && result.status !== "duplicate") return true;
        return result.requestId === request.requestId && result.measurement.captureStreamId === request.captureStreamId
          && result.measurement.clientClockGeneration === request.clientClockGeneration
          && result.measurement.clientReceivedMonoMs === request.clientReceivedMonoMs;
      }),
    capture: (input, signal) => send("/api/observations/captures", input, signal,
      validateCaptureSubmission, validateCaptureIntakeResult, (request, result) => {
        return result.status !== "accepted" && result.status !== "duplicate" || captureReceiptMatches(request, result);
      }, true),
    analysis: (input, signal) => send("/api/observations/analyses", input, signal,
      validateObservationEnvelope, validateObservationIntakeResult, (request, result) => {
        if (result.status !== "accepted" && result.status !== "duplicate") return true;
        return analysisReceiptMatches(request, result);
      }, true),
    plan: (input, signal) => send("/api/observations/capture-plan-events", input, signal,
      validateCapturePlanEventSubmission, validateCapturePlanEventResult, (request, result) =>
        result.status !== "accepted" && result.status !== "duplicate" || planReceiptMatches(request, result), true),
    cancelPending() { generation++; client.cancelPending(); },
  };
}
