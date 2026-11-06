import {
  validateStudentCaptureSettingsQuery, validateStudentCaptureSettingsResult,
  type StudentCaptureSettingsQuery, type StudentCaptureSettingsResult,
} from "@runners-high/contracts";
import { createCookieJsonClient, CookieJsonError, securityCode, type CookieJsonOptions } from "../shared/cookie-json.ts";
import { captureJsonSnapshot } from "./transport.ts";

export interface StudentCaptureSettingsTransport {
  read(query: StudentCaptureSettingsQuery, signal: AbortSignal): Promise<StudentCaptureSettingsResult>;
  cancelPending(): void;
}
/** Scoped metadata only. Construction does not make a request or choose policy values. */
export function createStudentCaptureSettingsTransport(options: CookieJsonOptions = {}): StudentCaptureSettingsTransport {
  const client = createCookieJsonClient(options);
  let generation = 0;
  return {
    async read(supplied, signal) {
      let query: StudentCaptureSettingsQuery;
      try {
        const checked = validateStudentCaptureSettingsQuery(captureJsonSnapshot(supplied));
        if (!checked.ok) throw new Error();
        query = checked.value;
      } catch { return Object.freeze({ status: "rejected", reason: "invalid_payload" }); }
      const epoch = generation;
      let response;
      try { response = await client.post("/api/observations/capture-settings", query, signal); }
      catch (error) {
        if (epoch !== generation || signal.aborted) throw new CookieJsonError("aborted");
        if (error instanceof CookieJsonError && ["unauthenticated", "forbidden"].includes(error.code))
          return Object.freeze({ status: "rejected", reason: "unauthorized" });
        if (error instanceof CookieJsonError && error.code === "temporarily_unavailable")
          return Object.freeze({ status: "retryable_error", reason: "dependency_failure" });
        throw new CookieJsonError(error instanceof CookieJsonError ? error.code : "network_error");
      }
      if (epoch !== generation || signal.aborted) throw new CookieJsonError("aborted");
      const security = securityCode(response);
      if (security === "unauthenticated" || security === "forbidden") return Object.freeze({ status: "rejected", reason: "unauthorized" });
      if (security === "temporarily_unavailable") return Object.freeze({ status: "retryable_error", reason: "dependency_failure" });
      if (security === "csrf_rejected") throw new CookieJsonError(security);
      let checked;
      try { checked = validateStudentCaptureSettingsResult(captureJsonSnapshot(response.body)); }
      catch { throw new CookieJsonError("invalid_response"); }
      if (!checked.ok) throw new CookieJsonError("invalid_response");
      const result = checked.value;
      const status = result.status === "ready" ? 200 : result.status === "unavailable" || result.status === "retryable_error" ? 503
        : result.reason === "invalid_payload" ? 400 : 403;
      if (response.status !== status && !(result.status === "rejected" && result.reason === "invalid_payload" && [413, 415].includes(response.status)))
        throw new CookieJsonError("invalid_response");
      if (result.status === "ready" && ["facilityId", "studentId", "deviceId"].some(key => result.settings[key as keyof typeof query] !== query[key as keyof typeof query]))
        throw new CookieJsonError("invalid_response");
      return captureJsonSnapshot(result) as StudentCaptureSettingsResult;
    },
    cancelPending() { generation++; client.cancelPending(); },
  };
}
