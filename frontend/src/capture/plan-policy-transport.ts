import {
  validateCapturePlanPolicyRequest, validateCapturePlanPolicyResult,
  type CapturePlanPolicyRequest, type CapturePlanPolicyResult,
} from "@runners-high/contracts";
import { createCookieJsonClient, CookieJsonError, type CookieJsonOptions } from "../shared/cookie-json.ts";

export interface CapturePlanPolicyTransport {
  prepare(request: CapturePlanPolicyRequest, signal: AbortSignal): Promise<CapturePlanPolicyResult>;
  cancelPending(): void;
}
const securityStatuses: Readonly<Record<string, readonly number[]>> = {
  unauthenticated: [401], forbidden: [403], device_denied: [403], invalid_payload: [400, 413, 415],
  temporarily_unavailable: [503], csrf_rejected: [403],
};
/** Construction is inert. Only scoped metadata travels through the existing cookie/CSRF client. */
export function createCapturePlanPolicyTransport(options: CookieJsonOptions = {}): CapturePlanPolicyTransport {
  const client = createCookieJsonClient(options);
  let generation = 0;
  return {
    async prepare(input, signal) {
      const request = validateCapturePlanPolicyRequest(input);
      if (!request.ok) throw new CookieJsonError("invalid_input");
      const epoch = generation;
      let response;
      try { response = await client.post("/api/observations/capture-plan-policies", request.value, signal); }
      catch (error) {
        if (signal.aborted || generation !== epoch) throw new CookieJsonError("aborted");
        throw error;
      }
      if (signal.aborted || generation !== epoch) throw new CookieJsonError("aborted");
      const body = response.body;
      if (body !== null && typeof body === "object" && !Array.isArray(body)
        && Reflect.ownKeys(body).length === 1 && Object.hasOwn(body, "code")) {
        const code = (body as { code: unknown }).code;
        if (typeof code === "string" && Object.hasOwn(securityStatuses, code) && securityStatuses[code]?.includes(response.status))
          throw new CookieJsonError(code, response.status);
        throw new CookieJsonError("invalid_response");
      }
      const checked = validateCapturePlanPolicyResult(body);
      if (!checked.ok) throw new CookieJsonError("invalid_response");
      const result = checked.value;
      const expected = result.status === "ready" ? 200 : result.status === "conflict" ? 409 : result.status === "rejected" ? 403 : 503;
      if (response.status !== expected || result.requestId !== request.value.requestId
        || (result.status === "ready" && (["facilityId", "studentId", "deviceId", "captureStreamId"] as const)
          .some(key => result.policy[key] !== request.value[key]))) throw new CookieJsonError("invalid_response");
      return result;
    },
    cancelPending() { generation++; client.cancelPending(); },
  };
}
