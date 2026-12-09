import type {
  CaptureSubmission, EvidenceFetchRequest, EvidenceImageMimeType, LocalEvidenceRef, LocalPhotoRelayOffer, LocalPhotoRelayImage,
  StoredCapture,
} from "@runners-high/contracts";

export interface CaptureOwner {
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
}
export interface CaptureSessionBinding extends CaptureOwner {
  readonly clientInstanceId: string;
  readonly sessionId: string;
  readonly sessionRevision: number;
}
export interface CaptureStoragePolicy {
  readonly version: string;
  /** Initial product policy is seven days; changing to one day requires an explicit policy. */
  readonly retentionDays: 1 | 7;
  readonly maxLocalImageBytes: number;
  /** Zero explicitly disables a reserve. Browser origin quota is NOT disk free space. */
  readonly minFreeBytes: number;
  readonly maxTransferGraceMs: number;
}
export type LocalPhotoFailure = "unsupported" | "permission_required" | "storage_full"
  | "capacity_unknown" | "storage_error" | "index_error" | "index_conflict"
  | "file_conflict" | "missing" | "expired" | "cancelled" | "unauthorized" | "busy"
  | "invalid_input" | "request_expired" | "transfer_failed";

/** Minimal File System Access surface. Concrete browser handles are persisted by IndexedDB. */
export interface PhotoFileHandle {
  readonly kind: "file";
  getFile(): Promise<File>;
  createWritable(options?: { keepExistingData?: boolean }): Promise<{
    write(data: Uint8Array): Promise<void>;
    close(): Promise<void>;
    abort(): Promise<void>;
  }>;
}
export interface PhotoDirectoryHandle {
  readonly kind: "directory";
  isSameEntry?(other: PhotoDirectoryHandle): Promise<boolean>;
  queryPermission(options: { mode: "readwrite" }): Promise<PermissionState>;
  requestPermission(options: { mode: "readwrite" }): Promise<PermissionState>;
  getFileHandle(name: string, options?: { create?: boolean }): Promise<PhotoFileHandle>;
  removeEntry(name: string): Promise<void>;
}
export interface LocalFolderRecord {
  readonly folderId: string;
  readonly owner: CaptureOwner;
  readonly handle: PhotoDirectoryHandle;
}
export interface LocalPhotoRecord {
  readonly revision: number;
  /** First verified close/readback recorded by a committed index transaction; never reset on permission errors. */
  readonly storedAt: string | null;
  readonly sessionId: string;
  readonly folderId: string;
  /** Opaque app filename, never supplied by the network and never a path. */
  readonly fileName: string;
  readonly ref: LocalEvidenceRef;
  /** Fixed at creation so later policy changes cannot extend existing retention. */
  readonly policy: CaptureStoragePolicy;
  readonly lastFailure: LocalPhotoFailure | null;
}
export interface LocalPhotoIndex {
  get(evidenceId: string): Promise<LocalPhotoRecord | null>;
  getByCapture(owner: CaptureOwner, captureId: string): Promise<LocalPhotoRecord | null>;
  range(owner: CaptureOwner, sessionId: string, start: string, end: string): Promise<readonly LocalPhotoRecord[]>;
  /** Atomic CAS. The quota mode changes only the filename of a never-stored reservation. */
  put(record: LocalPhotoRecord, expectedRevision: number | null, mode?: "rotate-quota-reservation"): Promise<boolean>;
  list(): Promise<readonly LocalPhotoRecord[]>;
  rememberFolder(folder: LocalFolderRecord): Promise<void>;
  getFolder(folderId: string): Promise<LocalFolderRecord | null>;
}
export interface CaptureClock { now(): number }
export interface ExclusiveLease { release(): void }
export interface CaptureLocks {
  /** No queue. null means another tab currently owns the lock. Unsupported must reject. */
  tryAcquire(key: string, signal?: AbortSignal): Promise<ExclusiveLease | null>;
}
export interface SaveLocalPhoto {
  readonly capture: CaptureSubmission;
  readonly evidenceId: string;
  readonly captureTimeTrust: StoredCapture["timeTrust"];
  readonly bytes: Uint8Array;
  readonly mimeType: EvidenceImageMimeType;
  readonly folderId: string;
  readonly policy: CaptureStoragePolicy;
}
export type SaveLocalPhotoResult =
  | { readonly status: "stored"; readonly ref: LocalEvidenceRef }
  | { readonly status: "failed"; readonly reason: LocalPhotoFailure; readonly ref: LocalEvidenceRef | null };
export interface CleanupPhotoResult {
  readonly evidenceId: string;
  readonly status: "deleted" | "missing" | "skipped" | "failed";
  readonly reason: LocalPhotoFailure | null;
}
export type FindLocalPhotoResult =
  | { readonly status: "found"; readonly fileName: string }
  | { readonly status: "failed"; readonly reason: LocalPhotoFailure };
export type ReadLocalPhotoResult =
  | { readonly status: "consumed" }
  | { readonly status: "failed"; readonly reason: LocalPhotoFailure };
/** A genuine server permit is converted to these exact file selectors, without report/job identities. */
export interface LocalPhotoSelection extends CaptureOwner {
  readonly selectionId: string;
  readonly captureId: string;
  readonly evidenceId: string;
  readonly expectedHash: string;
  readonly capturedAt: string;
  readonly mimeType: EvidenceImageMimeType;
  readonly byteSize: number;
  readonly requestedAt: string;
  readonly expiresAt: string;
}
export interface LocalPhotoStorePorts {
  readonly index: LocalPhotoIndex;
  readonly locks: CaptureLocks;
  readonly clock: CaptureClock;
  readonly currentOwner: () => CaptureOwner | null;
  /** Authenticated request channel/owner decision, not request.requesterScope as a credential. */
  readonly authorizeRequest: (request: EvidenceFetchRequest) => Promise<boolean>;
  /** Separate permit authority; absence denies the minimal selector path. */
  readonly authorizeSelection?: (selection: LocalPhotoSelection) => Promise<boolean>;
  /** Selected-folder disk capacity, or null if this platform cannot measure it. */
  readonly freeBytes: (folder: LocalFolderRecord) => Promise<number | null>;
}
export interface LocalPhotoStore {
  save(input: SaveLocalPhoto, signal?: AbortSignal): Promise<SaveLocalPhotoResult>;
  cleanup(signal?: AbortSignal): Promise<readonly CleanupPhotoResult[]>;
  find(evidenceId: string, signal?: AbortSignal): Promise<FindLocalPhotoResult>;
  readRelay(offer: LocalPhotoRelayOffer, consume: (bytes: Uint8Array<ArrayBuffer>, image?: LocalPhotoRelayImage) => Promise<void>,
    signal: AbortSignal): Promise<ReadLocalPhotoResult>;
  /** Exact bytes are available only inside a bounded lease; beforeRead runs after taking it. */
  read(request: EvidenceFetchRequest | LocalPhotoSelection,
    consume: (bytes: Uint8Array, signal: AbortSignal) => Promise<void>,
    signal?: AbortSignal, beforeRead?: (leaseSignal: AbortSignal) => Promise<boolean>): Promise<ReadLocalPhotoResult>;
}
export type CameraFailure = "unsupported" | "permission_denied" | "device_missing"
  | "device_busy" | "interrupted" | "not_ready" | "cancelled" | "invalid_input" | "capture_failed";
/** A single immutable sample belongs to the pixels, never the later encoding/upload completion. */
export interface CaptureTimeReading {
  readonly capturedAt: string;
  readonly clockSyncId: string | null;
  readonly clockUncertaintyMs: number | null;
  readonly generation: string;
  readonly observedMonotonicMs: number;
}
export interface CaptureTimeReader {
  readonly frameTimingBudgetMs: number;
  read(): CaptureTimeReading;
  monotonicNow(): number;
}
export interface CameraFrame {
  /** Immutable Blob; both model routes must decode this same stored image, not recapture video. */
  readonly image: Blob;
  readonly capturedAt: string;
  readonly reading: CaptureTimeReading;
  readonly width: number;
  readonly height: number;
}
export interface CameraCapturePort {
  capture(signal: AbortSignal): Promise<CameraFrame>;
  stop(): void;
}
export interface CapturePolicy {
  readonly version: string;
  readonly analysisScheduleVersion: string;
  readonly cadenceMs: number;
  readonly maxLatenessMs: number;
  readonly frameTimeoutMs: number;
  readonly processingTimeoutMs: number;
  readonly mimeType: EvidenceImageMimeType;
  readonly targetScope: CaptureSubmission["targetScope"];
}
export interface CaptureRun {
  readonly binding: CaptureSessionBinding;
  readonly captureStreamId: string;
  readonly slotIdPrefix: string;
  readonly policy: CapturePolicy;
  readonly folderId: string;
  readonly storagePolicy: CaptureStoragePolicy;
}
export interface CapturePlanEvent {
  readonly kind: "plan_started" | "plan_stopped";
  readonly run: CaptureRun;
  readonly anchorAt: string;
  readonly at: string;
}
export interface CaptureSlotEvent {
  readonly kind: "slot_skipped";
  readonly run: CaptureRun;
  /** Compact contiguous range avoids a timer catch-up storm after suspension. */
  readonly firstOrdinal: number;
  readonly count: number;
  readonly scheduledAt: string;
  readonly at: string;
  readonly reason: "busy" | "late" | "camera_error" | "cancelled" | "processing_error";
}
export interface ProducedCapture {
  readonly run: CaptureRun;
  readonly capture: CaptureSubmission;
  readonly scheduledAt: string;
  readonly image: Blob;
  readonly local: SaveLocalPhotoResult;
}
export type CaptureProducerEvent = CapturePlanEvent | CaptureSlotEvent
  | { readonly kind: "capture_completed"; readonly captureId: string; readonly run: CaptureRun; readonly at: string }
  | { readonly kind: "interrupted"; readonly run: CaptureRun; readonly at: string; readonly reason: string };
