import {
  INTERVAL_EVIDENCE_PATH, validateIntervalEvidenceSelection, validateIntervalEvidencePermit, validateIntervalEvidenceResult,
  type IntervalEvidenceSelection, type IntervalEvidencePermit, type IntervalEvidenceResult,
} from "@runners-high/contracts";
import { CookieJsonError, createCookieJsonClient, securityCode, type CookieJsonOptions, type CookieJsonResponse } from "../shared/cookie-json.ts";
export interface IntervalEvidenceTransport {
  select(selection: IntervalEvidenceSelection, signal: AbortSignal): Promise<IntervalEvidenceResult>;
  receipt(permit: IntervalEvidencePermit, signal: AbortSignal): Promise<IntervalEvidenceResult>;
  release(permit: IntervalEvidencePermit, signal: AbortSignal): Promise<IntervalEvidenceResult>;
  upload(permit: IntervalEvidencePermit, bytes: Uint8Array, signal: AbortSignal): Promise<IntervalEvidenceResult>;
  cancelPending(): void;
}
export function intervalEvidenceCommand(p: IntervalEvidencePermit) {
  return { schemaVersion: 1 as const, scope: { facilityId: p.facilityId, studentId: p.studentId, deviceId: p.deviceId }, permitId: p.permitId, fence: p.fence };
}
function permit(input: IntervalEvidencePermit): IntervalEvidencePermit { const p = validateIntervalEvidencePermit(input); if (!p.ok) throw new CookieJsonError("invalid_input"); return p.value; }
function result(response: CookieJsonResponse): IntervalEvidenceResult {
  const security = securityCode(response); if (security) throw new CookieJsonError(security, response.status);
  const checked = validateIntervalEvidenceResult(response.body);
  if (!checked.ok || ![200, 400, 401, 403, 409, 410, 413, 415, 503].includes(response.status)) throw new CookieJsonError("invalid_response", response.status);
  const expected = checked.value.status === "permitted" || checked.value.status === "stored" || checked.value.status === "released" ? [200]
    : checked.value.status === "unavailable" ? [409, 410] : checked.value.status === "retryable_error" ? [503] : [400, 401, 403, 413, 415];
  if (!expected.includes(response.status)) throw new CookieJsonError("invalid_response", response.status);
  return checked.value;
}
function bound(value: IntervalEvidenceResult, selected: IntervalEvidencePermit): IntervalEvidenceResult {
  if (value.status === "stored" && (value.ack.permitId !== selected.permitId || value.ack.evidenceId !== selected.evidenceId || value.ack.contentHash !== selected.contentHash)) throw new CookieJsonError("invalid_response");
  if (value.status === "permitted" && JSON.stringify(value.permit) !== JSON.stringify(selected)) throw new CookieJsonError("invalid_response");
  return value;
}
export function createIntervalEvidenceTransport(options: CookieJsonOptions = {}): IntervalEvidenceTransport {
  const client = createCookieJsonClient(options);
  return {
    async select(input, signal) {
      const checked = validateIntervalEvidenceSelection(input); if (!checked.ok) throw new CookieJsonError("invalid_input");
      const value = result(await client.post(INTERVAL_EVIDENCE_PATH + "/select", checked.value, signal));
      if (value.status === "permitted" && (value.permit.evidenceId !== input.evidenceId || value.permit.facilityId !== input.scope.facilityId || value.permit.studentId !== input.scope.studentId || value.permit.deviceId !== input.scope.deviceId
        || Object.keys(input.source).some(k => input.source[k as keyof typeof input.source] !== value.permit.source[k as keyof typeof input.source]))) throw new CookieJsonError("invalid_response");
      return value;
    },
    async receipt(input, signal) { const p = permit(input); return bound(result(await client.post(INTERVAL_EVIDENCE_PATH + "/receipt", intervalEvidenceCommand(p), signal)), p); },
    async release(input, signal) { const p = permit(input); return bound(result(await client.post(INTERVAL_EVIDENCE_PATH + "/release", intervalEvidenceCommand(p), signal)), p); },
    async upload(input, bytes, signal) {
      const p = permit(input); if (!(bytes instanceof Uint8Array) || bytes.byteLength !== p.byteSize) throw new CookieJsonError("invalid_input");
      const response = await client.postBytes(INTERVAL_EVIDENCE_PATH + "/content", new Blob([new Uint8Array(bytes)], { type: p.mimeType }), {
        "X-RHV-Facility": p.facilityId, "X-RHV-Student": p.studentId, "X-RHV-Device": p.deviceId,
        "X-RHV-Evidence-Permit": p.permitId, "X-RHV-Evidence-Fence": String(p.fence),
      }, signal);
      return bound(result(response), p);
    },
    cancelPending: () => client.cancelPending(),
  };
}
