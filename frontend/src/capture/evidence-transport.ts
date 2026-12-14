import {
  evidenceBindingsMatch, isServiceRecord, validateEvidenceFetchRequest, validateEvidenceStorageAck,
  validateLocalEvidenceRef, type EvidenceFetchRequest, type EvidenceStorageAck, type LocalEvidenceRef,
} from "@runners-high/contracts";
import { isCaptureOwner, sameOwner } from "../../lib/capture/policy.ts";
import type { CaptureOwner } from "../../lib/capture/types.ts";
import { CookieJsonError, createCookieJsonClient, securityCode, type CookieJsonOptions, type CookieJsonResponse } from "../shared/cookie-json.ts";

export interface StudentEvidenceTransport {
  register(ref: LocalEvidenceRef, signal: AbortSignal): Promise<LocalEvidenceRef>;
  poll(owner: CaptureOwner, signal: AbortSignal): Promise<readonly EvidenceFetchRequest[]>;
  receipt(request: EvidenceFetchRequest, signal: AbortSignal): Promise<EvidenceStorageAck | null>;
  upload(request: EvidenceFetchRequest, bytes: Uint8Array, signal: AbortSignal): Promise<EvidenceStorageAck>;
  cancelPending(): void;
}

export function evidenceOwner(owner: CaptureOwner): CaptureOwner {
  return { facilityId: owner.facilityId, studentId: owner.studentId, deviceId: owner.deviceId };
}

function result(response: CookieJsonResponse): unknown {
  const { status, body } = response;
  const security = securityCode(response);
  if (security) throw new CookieJsonError(security, status);
  if (!isServiceRecord(body) || Reflect.ownKeys(body).length !== 2)
    throw new CookieJsonError("invalid_response", status);
  if (status === 200 && body.status === "ok" && Object.hasOwn(body, "value")) return body.value;
  if (typeof body.reason === "string") {
    const reason = body.reason;
    if (status === 503 && body.status === "retryable_error") throw new CookieJsonError("dependency_failure", status);
    if (status === 401 || status === 403) throw new CookieJsonError("unauthorized", status);
    if (status === 410) throw new CookieJsonError("unavailable", status);
    if (status === 404 && reason === "request_unavailable") throw new CookieJsonError(reason, status);
    if (status === 409 && reason === "receipt_pending") throw new CookieJsonError(reason, status);
    if (status === 409 && body.status === "conflict")
      throw new CookieJsonError(reason === "receipt_available" ? reason : "conflict", status);
    if ([400, 413, 415].includes(status) && body.status === "rejected") throw new CookieJsonError("invalid_payload", status);
  }
  throw new CookieJsonError("invalid_response", status);
}

function checkedRequest(request: EvidenceFetchRequest): EvidenceFetchRequest {
  const checked = validateEvidenceFetchRequest(request);
  if (!checked.ok) throw new CookieJsonError("invalid_input");
  return checked.value;
}

function ack(response: CookieJsonResponse, request: EvidenceFetchRequest): EvidenceStorageAck {
  const checked = validateEvidenceStorageAck(result(response));
  if (!checked.ok || checked.value.requestId !== request.requestId || checked.value.contentHash !== request.expectedHash)
    throw new CookieJsonError("invalid_response", response.status);
  return checked.value;
}

export function createStudentEvidenceTransport(options: CookieJsonOptions = {}): StudentEvidenceTransport {
  const client = createCookieJsonClient(options);
  return {
    async register(input, signal) {
      const ref = validateLocalEvidenceRef(input);
      if (!ref.ok) throw new CookieJsonError("invalid_input");
      const response = await client.post("/api/evidence/local", ref.value, signal);
      const saved = validateLocalEvidenceRef(result(response));
      if (!saved.ok || !evidenceBindingsMatch(saved.value, ref.value) || saved.value.mimeType !== ref.value.mimeType
        || saved.value.byteSize !== ref.value.byteSize || saved.value.capturedAt !== ref.value.capturedAt)
        throw new CookieJsonError("invalid_response", response.status);
      return saved.value;
    },
    async poll(input, signal) {
      const owner = evidenceOwner(input);
      if (!isCaptureOwner(owner)) throw new CookieJsonError("invalid_input");
      const response = await client.post("/api/evidence/requests", owner, signal);
      const raw = result(response);
      if (!Array.isArray(raw)) throw new CookieJsonError("invalid_response", response.status);
      const seen = new Set<string>();
      return raw.map(value => {
        const checked = validateEvidenceFetchRequest(value);
        if (!checked.ok || !sameOwner(checked.value, owner) || checked.value.status !== "waiting_device"
          || seen.has(checked.value.requestId)) throw new CookieJsonError("invalid_response", response.status);
        seen.add(checked.value.requestId);
        return checked.value;
      });
    },
    async receipt(input, signal) {
      const request = checkedRequest(input);
      try {
        const response = await client.post("/api/evidence/receipt", { ...evidenceOwner(request), requestId: request.requestId }, signal);
        return ack(response, request);
      } catch (error) {
        if (error instanceof CookieJsonError && error.code === "receipt_pending") return null;
        throw error;
      }
    },
    async upload(input, bytes, signal) {
      const request = checkedRequest(input);
      if (request.status !== "waiting_device" || bytes.byteLength !== request.byteSize)
        throw new CookieJsonError("invalid_input");
      const body = new Blob([new Uint8Array(bytes)], { type: request.mimeType });
      const response = await client.postBytes("/api/evidence/content", body, {
        "X-RHV-Facility": request.facilityId, "X-RHV-Student": request.studentId,
        "X-RHV-Device": request.deviceId, "X-RHV-Evidence-Request": request.requestId,
      }, signal);
      return ack(response, request);
    },
    cancelPending: () => client.cancelPending(),
  };
}
