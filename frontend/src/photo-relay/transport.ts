import {
  isObservationHash, isServiceId, isServiceInstant, isServiceRecord,
  type LocalPhotoRelayOffer, type LocalPhotoRelayOwner, type LocalPhotoRelaySource, type LocalPhotoRelayTicket,
  type LocalPhotoRelayUnavailable,
} from "@runners-high/contracts";
import { ApiRequestError, request } from "../ui/http.ts";

const requests = "/api/local-photos/requests";
const device = "/api/local-photos/device";
const maxImageBytes = 16_777_216;
const abortable = (signal: AbortSignal): typeof fetch =>
  (input, init) => fetch(input, { ...init, signal });

export async function createPhotoTicket(source: LocalPhotoRelaySource, evidenceId: string, signal: AbortSignal): Promise<LocalPhotoRelayTicket> {
  const reply = await request<unknown>(requests, { method: "POST", body: { ...source, evidenceId } }, abortable(signal));
  if (!isServiceRecord(reply) || !isServiceId(reply.requestId) || !isServiceInstant(reply.expiresAt))
    throw new ApiRequestError(502, "invalid_response", "사진 요청을 확인하지 못했습니다.");
  return { requestId: reply.requestId, expiresAt: reply.expiresAt };
}

async function checked(response: Response): Promise<void> {
  if (response.ok) return;
  const body: unknown = await response.json().catch(() => null);
  const code = isServiceRecord(body) && typeof body.code === "string" ? body.code : `http_${response.status}`;
  throw new ApiRequestError(response.status, code, "사진을 열 수 없습니다.");
}

export async function receivePhoto(requestId: string, signal: AbortSignal): Promise<Blob> {
  const response = await fetch(`${requests}/${encodeURIComponent(requestId)}/view`, {
    credentials: "same-origin", cache: "no-store", signal,
  });
  await checked(response);
  const contentLength = Number(response.headers.get("Content-Length"));
  if (response.headers.get("Content-Type") !== "image/jpeg" || contentLength < 4 || contentLength > maxImageBytes) {
    await response.body?.cancel();
    throw new ApiRequestError(502, "invalid_response", "사진을 확인하지 못했습니다.");
  }
  return response.blob();
}

export async function cancelPhoto(requestId: string) {
  await request(`${requests}/${encodeURIComponent(requestId)}`, { method: "DELETE" }).catch(() => undefined);
}

export async function pollPhoto(owner: LocalPhotoRelayOwner, signal: AbortSignal): Promise<LocalPhotoRelayOffer | null> {
  const reply = await request<unknown>(`${device}/poll`, { method: "POST", body: {
    facilityId: owner.facilityId, studentId: owner.studentId, deviceId: owner.deviceId,
  } }, abortable(signal));
  if (!isServiceRecord(reply) || owner.facilityId !== reply.facilityId || owner.studentId !== reply.studentId || owner.deviceId !== reply.deviceId
    || !isServiceId(reply.requestId) || !isServiceInstant(reply.expiresAt) || !isServiceId(reply.captureId) || !isServiceInstant(reply.capturedAt)) return null;
  const { requestId, expiresAt, captureId, capturedAt, evidenceId, expectedHash, byteSize } = reply;
  if (evidenceId === null && expectedHash === null && byteSize === null)
    return { ...owner, requestId, expiresAt, captureId, capturedAt, evidenceId, expectedHash, byteSize };
  if (!isServiceId(evidenceId) || !isObservationHash(expectedHash) || typeof byteSize !== "number"
    || !Number.isSafeInteger(byteSize) || byteSize < 4 || byteSize > maxImageBytes) return null;
  return { ...owner, requestId, expiresAt, captureId, capturedAt, evidenceId, expectedHash, byteSize };
}

export async function sendPhoto(offer: LocalPhotoRelayOffer, bytes: Uint8Array<ArrayBuffer>, signal: AbortSignal): Promise<void> {
  if (signal.aborted || bytes.byteLength > maxImageBytes) throw new Error("invalid_photo");
  const csrf = await fetch("/api/auth/csrf", { credentials: "same-origin", cache: "no-store", signal });
  await checked(csrf);
  const body: unknown = await csrf.json();
  if (!isServiceRecord(body) || typeof body.token !== "string") throw new Error("csrf_unavailable");
  const response = await fetch(`${device}/${encodeURIComponent(offer.requestId)}/image`, {
    method: "POST", credentials: "same-origin", cache: "no-store", signal,
    headers: { "Content-Type": "image/jpeg", "X-CSRF-TOKEN": body.token },
    body: bytes,
  });
  await checked(response);
}

export async function photoUnavailable(offer: LocalPhotoRelayOffer, reason: LocalPhotoRelayUnavailable, signal: AbortSignal): Promise<void> {
  await request(`${device}/${encodeURIComponent(offer.requestId)}/unavailable`, { method: "POST", body: { reason } }, abortable(signal));
}
