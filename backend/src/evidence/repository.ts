import type { EvidenceAsset, EvidenceBinding, EvidenceFetchRequest, LocalEvidenceRef } from "@runners-high/contracts";
import type { ObservationScope } from "../observations/intake.js";
import type { EvidenceBlobDescriptor } from "./file-store.js";

/** Deliberate domain rollback, safe to propagate; adapters sanitize all other storage errors. */
export class EvidenceTransactionAbort extends Error {
  constructor() { super("Evidence transaction aborted"); }
}

/** Server-only policy snapshot. A delivery retry cannot extend either deadline. */
export interface StoredEvidenceRequest {
  readonly request: EvidenceFetchRequest;
  readonly deduplicationKey: string;
  readonly serverExpiresAt: string;
  readonly serverRetentionPolicyVersion: string;
}
export interface StoredEvidenceAsset {
  readonly asset: EvidenceAsset;
  /** Private storage reference. Never serialize this envelope to the client. */
  readonly blob: EvidenceBlobDescriptor;
}
/** Synchronous transaction body: no network/file I/O or async callback while holding a DB lock. */
export interface EvidenceTransaction {
  getLocal(binding: EvidenceBinding): LocalEvidenceRef | null;
  putLocal(record: LocalEvidenceRef): void;
  getRequest(requestId: string): StoredEvidenceRequest | null;
  findRequest(deduplicationKey: string): StoredEvidenceRequest | null;
  listRequests(scope: ObservationScope): readonly StoredEvidenceRequest[];
  putRequest(record: StoredEvidenceRequest): void;
  getAsset(assetId: string): StoredEvidenceAsset | null;
  listAssets(binding: EvidenceBinding): readonly StoredEvidenceAsset[];
  putAsset(record: StoredEvidenceAsset): void;
}
export interface EvidenceRepository {
  /** Serializable, durable commit before resolve; detached records and rollback on exception. */
  transaction<T>(operation: (transaction: EvidenceTransaction) => T): Promise<T>;
}
