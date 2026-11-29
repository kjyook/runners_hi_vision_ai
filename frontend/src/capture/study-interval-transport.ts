import {
  STUDY_INTERVAL_PREPARE_PATH, STUDY_INTERVAL_SYNC_PATH, STUDY_INTERVAL_RECEIPTS_PATH, STUDY_SYNC_LIMITS,
  canonicalStudyInterval, validateStudyIntervalPrepareRequest, validateStudyIntervalPrepareResult,
  validateStudyIntervalSyncSubmission, validateStudyIntervalSyncResult, validateStudyIntervalQueued, validateStudyIntervalReceiptPending, isObservationHash,
  type StudyIntervalPrepareRequest, type StudyIntervalPrepareResult, type StudyIntervalSyncSubmission, type StudyIntervalQueued, type StudyIntervalSyncResult, type StudyIntervalReceiptLookup,
} from "@runners-high/contracts";
import { CookieJsonError, createCookieJsonClient, securityCode, type CookieJsonOptions } from "../shared/cookie-json.ts";

export interface StudyIntervalTransport {
  prepare(request: StudyIntervalPrepareRequest, signal: AbortSignal): Promise<StudyIntervalPrepareResult>;
  sync(submission: StudyIntervalSyncSubmission, signal: AbortSignal): Promise<StudyIntervalSyncResult | (StudyIntervalQueued & { readonly receiptId?: string })>;
  receipt?(id: string, signal: AbortSignal): Promise<StudyIntervalReceiptLookup>;
  cancelPending(): void;
}
export async function studyCanonicalHash(value: unknown): Promise<string> {
  const bytes = new TextEncoder().encode(canonicalStudyInterval(value));
  const result = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(result), n => n.toString(16).padStart(2, "0")).join("");
}
/** Uses existing same-origin cookie/CSRF boundary; no images or per-photo HTTP are available here. */
export function createStudyIntervalTransport(options: CookieJsonOptions = {}): StudyIntervalTransport {
  const client = createCookieJsonClient({ ...options, maxResponseBytes: options.maxResponseBytes ?? STUDY_SYNC_LIMITS.maxBytes });
  let generation = 0;
  return {
    async prepare(input, signal) {
      const request = validateStudyIntervalPrepareRequest(input); if (!request.ok) throw new CookieJsonError("invalid_input");
      const epoch = generation, response = await client.post(STUDY_INTERVAL_PREPARE_PATH, request.value, signal);
      if (signal.aborted || epoch !== generation) throw new CookieJsonError("aborted");
      const security = securityCode(response); if (security) throw new CookieJsonError(security, response.status);
      const checked = validateStudyIntervalPrepareResult(response.body); if (!checked.ok) throw new CookieJsonError("invalid_response");
      const result = checked.value;
      const expected = result.status === "ready" ? 200 : result.status === "retryable_error" ? 503 : 403;
      if (response.status !== expected) throw new CookieJsonError("invalid_response");
      if (result.status === "ready") {
        if ((["facilityId", "studentId", "deviceId"] as const).some(key => result.policy.scope[key] !== request.value[key])
          || canonicalStudyInterval(result.policy.model) !== canonicalStudyInterval(request.value.model)
          || await studyCanonicalHash(result.policy) !== result.policyHash) throw new CookieJsonError("invalid_response");
        for (const source of result.sources) if (await studyCanonicalHash(source.batch) !== source.receipt.contentHash) throw new CookieJsonError("invalid_response");
      }
      if (signal.aborted || epoch !== generation) throw new CookieJsonError("aborted");
      return result;
    },
    async sync(input, signal) {
      const checked = validateStudyIntervalSyncSubmission(input); if (!checked.ok) throw new CookieJsonError("invalid_input");
      const epoch = generation, response = await client.post(STUDY_INTERVAL_SYNC_PATH, checked.value, signal);
      if (signal.aborted || epoch !== generation) throw new CookieJsonError("aborted");
      const security = securityCode(response); if (security) throw new CookieJsonError(security, response.status);
      if (response.status === 202) {
        const result = validateStudyIntervalQueued(response.body);
        if (!result.ok || result.value.batchId !== checked.value.batch.batchId
          || result.value.submissionHash !== await studyCanonicalHash(checked.value)) throw new CookieJsonError("invalid_response");
        let receiptId: string | undefined;
        if (response.location !== undefined) {
          receiptId = await studyCanonicalHash({batchId: checked.value.batch.batchId,
            snapshotId: checked.value.recentState?.snapshotId ?? null});
          if (response.location !== STUDY_INTERVAL_RECEIPTS_PATH + receiptId) throw new CookieJsonError("invalid_response");
        }
        if (signal.aborted || epoch !== generation) throw new CookieJsonError("aborted");
        return receiptId === undefined ? result.value : { ...result.value, receiptId };
      }
      const result = validateStudyIntervalSyncResult(response.body); if (!result.ok) throw new CookieJsonError("invalid_response");
      const batch = result.value.batch, expected = batch.status === "accepted" ? 201 : batch.status === "duplicate" ? 200
        : batch.status === "conflict" ? 409 : batch.status === "retryable_error" ? 503 : "reason" in batch && batch.reason === "invalid_payload" ? 400 : 403;
      if (response.status !== expected) throw new CookieJsonError("invalid_response");
      return result.value;
    },
    async receipt(id, signal) {
      if (!isObservationHash(id)) throw new CookieJsonError("invalid_input");
      const epoch = generation;
      const unavailable = {schemaVersion: 1, status: "retry_submission"} as const;
      let response;
      try { response = await client.get(STUDY_INTERVAL_RECEIPTS_PATH + id, signal); }
      catch (error) {
        if (error instanceof CookieJsonError && error.status === 404) return unavailable;
        throw error;
      }
      if (signal.aborted || epoch !== generation) throw new CookieJsonError("aborted");
      const security = securityCode(response);
      if (security) throw new CookieJsonError(security, response.status);
      if (response.status === 404) return unavailable;
      const pending = validateStudyIntervalReceiptPending(response.body);
      if (pending.ok && response.status === (pending.value.status === "pending" ? 202 : 200)) return pending.value;
      const result = validateStudyIntervalSyncResult(response.body);
      if (response.status !== 200 || !result.ok) throw new CookieJsonError("invalid_response");
      return result.value;
    },
    cancelPending() { generation++; client.cancelPending(); },
  };
}
