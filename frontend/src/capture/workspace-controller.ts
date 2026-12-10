import { type LocalPhotoRelayOffer, type LocalPhotoRelayImage, type CapturePlanEventReceipt, type CaptureStreamBinding, type DeviceConnectionView, type StudyIntervalRenewal, isServiceId, validateCapturePlanEventResult, validateStudentCaptureSettingsResult, type StudentCaptureSettings } from "@runners-high/contracts";
import type { AuthController } from "../auth/controller.ts";
import type { StudyWorkspaceController } from "../study/controller.ts";
import { createCaptureTimeSource, type CaptureTimeSource } from "../../lib/capture/capture-time.ts";
import { createBrowserCamera, type BrowserCamera } from "../../lib/capture/browser-camera.ts";
import { createBrowserCaptureLocks } from "../../lib/capture/browser-locks.ts";
import { openLocalPhotoIndex } from "../../lib/capture/indexed-db.ts";
import { createLocalPhotoStore } from "../../lib/capture/photo-store.ts";
import { createPhotoMaintenance, type PhotoMaintenance } from "../../lib/capture/maintenance.ts";
import { StudyCaptureProducer, type CaptureProducerState, type CaptureProducerPorts } from "../../lib/capture/scheduler.ts";
import { sameBinding, sameOwner } from "../../lib/capture/policy.ts";
import type { FindLocalPhotoResult, ReadLocalPhotoResult, LocalPhotoIndex, LocalPhotoStore, LocalPhotoStorePorts, LocalPhotoRecord, LocalFolderRecord, CaptureSessionBinding, CaptureTimeReading, PhotoDirectoryHandle, CaptureProducerEvent } from "../../lib/capture/types.ts";
import { CaptureProtocolController, type CaptureProtocolSnapshot } from "./protocol-controller.ts";
import { createCaptureCookieTransport, type CaptureApiTransport } from "./transport.ts";
import { openDeliveryStore } from "./delivery-store.ts";
import { DeliveryDispatcher, type DeliveryDispatcherOptions } from "./delivery-dispatcher.ts";
import type { CaptureAcknowledgement, DeliveryOwner, DeliveryGrant, DeliveryStore, DeliveryTimer, DeliveryDispatcherSnapshot } from "./delivery-types.ts";
import { createBrowserBehaviorModelRunner } from "./behavior-v15.ts";
import { StudentAnalysisPipeline, type AnalysisPersistence, type OnObservation, type StudentAnalysisSnapshot } from "./analysis-pipeline.ts";
import type { BehaviorModelRunner } from "./model-types.ts";
import { createStudentCaptureSettingsTransport, type StudentCaptureSettingsTransport } from "./settings-transport.ts";

import { CapturePlanPolicyController, type CapturePlanPolicyControllerOptions, type CapturePlanPolicySnapshot } from "./plan-policy-controller.ts";
import { createCapturePlanPolicyTransport, type CapturePlanPolicyTransport } from "./plan-policy-transport.ts";
import { openCapturePlanJournal, type CapturePlanJournal, type CapturePlanStart } from "./plan-journal.ts";
import type { StudentEvidenceTransport } from "./evidence-transport.ts";
import { StudentEvidenceWorkspace } from "./student-evidence-workspace.ts";
import { openStudyDetailStore, type StudyDetailStore } from "./study-detail-store.ts";
import { createStudyDetailPersistence } from "./study-detail-adapter.ts";
import { StudentIntervalController, type StudentIntervalSnapshot } from "./study-interval-controller.ts";
import { createStudyIntervalTransport, type StudyIntervalTransport } from "./study-interval-transport.ts";
import type { StudyStorageStatus } from "./study-storage-status.ts";
import type { IntervalEvidenceJournal } from "./interval-evidence-store.ts";
import type { IntervalEvidenceTransport } from "./interval-evidence-transport.ts";
import { IntervalEvidenceCoordinator, type IntervalEvidenceCoordinatorOptions } from "./interval-evidence-coordinator.ts";
import { withIntervalEvidenceCandidates } from "./interval-evidence-candidates.ts";
import { AcknowledgedIntervalPhotoPass, type IntervalPhotoCoordinator } from "./study-interval-evidence-pass.ts";


interface Source<T> { getSnapshot(): T; subscribe(listener: () => void): () => void }
type AuthSource = Pick<AuthController, "getSnapshot" | "subscribe">;
type StudySource = Pick<StudyWorkspaceController, "getSnapshot" | "subscribe" | "captureBinding" | "subscribeBeforeLeaseRenewal">;
type PhotoIndex = LocalPhotoIndex & { close(): void };
type Protocol = Pick<CaptureProtocolController, "getSnapshot" | "subscribe" | "prepare" | "retry" | "activeBinding" | "refresh" | "destroy">;
type Dispatcher = Pick<DeliveryDispatcher, "getSnapshot" | "subscribe" | "flush" | "refresh" | "stop">;
type Producer = Pick<StudyCaptureProducer, "getSnapshot" | "subscribe" | "start" | "stop" | "whenPlanSettled">
  & Partial<Pick<StudyCaptureProducer, "settledThrough" | "whenWorkSettled">>;
type ProtocolOptions = ConstructorParameters<typeof CaptureProtocolController>[0];
export interface CaptureWorkspaceRuntime {
  readonly settings: StudentCaptureSettingsTransport;
  readonly timer: DeliveryTimer;
  readonly monotonicNow: () => number;
  readonly nextId: () => string;
  readonly digestOwner: (owner: DeliveryOwner) => Promise<string>;
  readonly openPhotos: (name: string) => Promise<PhotoIndex>;
  readonly openDelivery: (name: string, settings: StudentCaptureSettings) => Promise<DeliveryStore>;
  readonly openPlans: (name: string) => Promise<CapturePlanJournal>;
  readonly openStudyDetails?: (name: string) => Promise<StudyDetailStore>;
  readonly createIntervalTransport?: () => StudyIntervalTransport;
  readonly openIntervalEvidenceJournal?: (name:string)=>Promise<IntervalEvidenceJournal>;
  readonly createIntervalEvidenceTransport?: ()=>IntervalEvidenceTransport;
  readonly createIntervalEvidenceCoordinator?: (options:IntervalEvidenceCoordinatorOptions)=>IntervalPhotoCoordinator;
  readonly intervalEvidenceCandidates?: typeof withIntervalEvidenceCandidates;
  readonly inspectStudyStorage?: () => Promise<StudyStorageStatus>;
  readonly createTransport: () => CaptureApiTransport;
  readonly createPlanPolicyTransport?: () => CapturePlanPolicyTransport;
  readonly createEvidenceTransport?: () => StudentEvidenceTransport;
  readonly evidenceStorage?: Pick<Storage, "getItem" | "setItem" | "removeItem">;
  readonly createTime: typeof createCaptureTimeSource;
  readonly createProtocol: (options: ProtocolOptions) => Protocol;
  readonly createCamera: typeof createBrowserCamera;
  readonly createStore: (ports: LocalPhotoStorePorts) => LocalPhotoStore;
  readonly createLocks: typeof createBrowserCaptureLocks;
  readonly createProducer: (ports: CaptureProducerPorts) => Producer;
  readonly createBehaviorModel: () => BehaviorModelRunner;
  readonly createDispatcher: (options: DeliveryDispatcherOptions) => Dispatcher;
  readonly maintenance: (store: Pick<LocalPhotoStore, "cleanup">, onFailure: () => void) => PhotoMaintenance;
  readonly chooseFolder: () => Promise<PhotoDirectoryHandle>;
  readonly cameraPermissionGranted?: () => Promise<boolean>;
}
const browserTimer: DeliveryTimer = { now: () => Date.now(), set: (cb, ms) => setTimeout(cb, ms), clear: h => clearTimeout(h as ReturnType<typeof setTimeout>) };
const evidenceRegistrationsPerRefresh = 8;
const evidenceIdlePollMs = 15_000;
const evidenceReceiptRetryMs = 2_000;
const evidenceMetadataScanMs = 60_000;
const evidenceTriggeredScanMinMs = 5_000;
const endStopWaitMs = 3_500;
function browserRuntime(): CaptureWorkspaceRuntime {
  return {
    settings: createStudentCaptureSettingsTransport(), timer: browserTimer,
    monotonicNow: () => performance.now(), nextId: () => crypto.randomUUID(),
    async digestOwner(owner) {
      const bytes = new TextEncoder().encode(JSON.stringify([owner.accountId, owner.facilityId, owner.studentId, owner.deviceId]));
      const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
      return Array.from(hash, byte => byte.toString(16).padStart(2, "0")).join("");
    },
    openPhotos: name => openLocalPhotoIndex({ name }),
    openDelivery: (name, settings) => openDeliveryStore({ name, policy: {
      maxRecords: settings.delivery.maxRecords, maxPayloadBytes: settings.delivery.maxPayloadBytes, maxAttempts: settings.delivery.maxAttempts,
      retryDelayMs: settings.delivery.retryDelayMs, entryTtlMs: settings.delivery.entryTtlMs, ackRetentionMs: settings.delivery.ackRetentionMs,
      leaseMs: settings.delivery.leaseMs,
    }, clock: { now: () => browserTimer.now() } }),
    openPlans: openCapturePlanJournal,
    openStudyDetails: name => openStudyDetailStore({ name, clock: browserTimer }),
    createIntervalTransport: createStudyIntervalTransport,
    intervalEvidenceCandidates: withIntervalEvidenceCandidates,
    createTransport: () => createCaptureCookieTransport(), createPlanPolicyTransport: createCapturePlanPolicyTransport, createTime: createCaptureTimeSource,
    createProtocol: options => new CaptureProtocolController(options), createCamera: createBrowserCamera,
    createStore: createLocalPhotoStore, createLocks: createBrowserCaptureLocks,
    createProducer: ports => new StudyCaptureProducer(ports), createBehaviorModel: () => createBrowserBehaviorModelRunner(), createDispatcher: options => new DeliveryDispatcher(options), maintenance: createPhotoMaintenance,
    async cameraPermissionGranted() {
      try { return (await navigator.permissions.query({ name: "camera" as PermissionName })).state === "granted"; }
      catch { return false; }
    },
    async chooseFolder() {
      const picker = (globalThis as typeof globalThis & { showDirectoryPicker?: (options: {mode: "readwrite"}) => Promise<PhotoDirectoryHandle> }).showDirectoryPicker;
      if (typeof picker !== "function") throw new Error("unsupported");
      return picker.call(globalThis, { mode: "readwrite" });
    },
  };
}
const emptyDelivery: DeliveryDispatcherSnapshot = Object.freeze({ phase: "idle", issue: null, queued: 0, acknowledged: 0, failed: 0, expired: 0 });
const emptyProducer: CaptureProducerState = Object.freeze({ phase: "idle", streamId: null, issue: null, inFlight: false });
const emptyProtocol: CaptureProtocolSnapshot = Object.freeze({ phase: "idle", binding: null, pendingStage: null, issue: null });
const emptyAnalysis: StudentAnalysisSnapshot = Object.freeze({ phase: "idle", issue: null, behavior: Object.freeze({phase: "idle", model: null, issue: null}), analysisQueued: 0, focusStatus: "unavailable" });
export interface CaptureWorkspaceSnapshot {
  readonly phase: "idle" | "unavailable" | "preparing" | "ready" | "error" | "destroyed";
  readonly visible: boolean;
  readonly issue: string | null;
  readonly folder: "missing" | "choosing" | "permission_required" | "ready";
  readonly camera: "idle" | "starting" | "ready" | "interrupted" | "error";
  readonly protocol: CaptureProtocolSnapshot;
  readonly planPolicy: CapturePlanPolicySnapshot["phase"] | null;
  readonly producer: CaptureProducerState;
  readonly delivery: DeliveryDispatcherSnapshot;
  readonly analysis: StudentAnalysisSnapshot;
  readonly interval: StudentIntervalSnapshot | null;
  readonly canPrepareCamera: boolean;
  readonly canCapture: boolean;
  readonly renewingCapture: boolean;
  readonly cadenceMs: number | null;
  readonly localSaved: number;
  readonly skipped: number;
  readonly lastPhoto: "none" | "stored" | "failed";
}
interface CaptureRenewal {
  phase: "closing_plan" | "restarting";
  resume: boolean;
  predecessor: { readonly plan: CapturePlanStart; readonly stoppedAt: string } | null;
}
interface OfflinePhotoRetention {
  readonly folder: LocalFolderRecord;
  readonly checkedAt: number;
  readonly registrationRevision: number;
}
function extendsConnection(previous: DeviceConnectionView | null, next: DeviceConnectionView | null): boolean {
  return !!previous && !!next && previous.status === "connected" && next.status === "connected"
    && sameOwner(previous, next) && next.registrationRevision === previous.registrationRevision
    && next.connectionRevision === previous.connectionRevision + 1
    && next.connectedAt >= previous.checkedAt && next.connectedAt < previous.expiresAt
    && next.checkedAt >= next.connectedAt && next.expiresAt >= previous.expiresAt;
}
function browserOffline(): boolean {
  return typeof navigator !== "undefined" && navigator.onLine === false;
}
function documentHidden(): boolean {
  return typeof document !== "undefined" && document.visibilityState === "hidden";
}
interface Resources {
  readonly owner: DeliveryOwner;
  readonly settings: StudentCaptureSettings;
  readonly photos: PhotoIndex;
  readonly delivery: DeliveryStore;
  readonly plans: CapturePlanJournal;
  readonly time: CaptureTimeSource;
  readonly transport: CaptureApiTransport;
  readonly protocol: Protocol;
  readonly planPolicy: CapturePlanPolicyController | null;
  readonly camera: BrowserCamera;
  readonly producer: Producer;
  readonly dispatcher: Dispatcher;
  readonly analysis: StudentAnalysisPipeline;
  readonly maintenance: PhotoMaintenance;
  readonly evidence: StudentEvidenceWorkspace | null;
  readonly interval: StudentIntervalController | null;
  readonly store: LocalPhotoStore;
  readonly disposeSubscriptions: readonly (() => void)[];
  grantAbort: AbortController;
  evidencePass: { readonly scope: CaptureDeliveryScope; readonly folder: LocalFolderRecord | null } | null;
  nextEvidencePoll: number;
  lastEvidenceScan: number;
  evidenceScanRequested: boolean;
  activePlan: CapturePlanStart | null;
  lastStop: ClosedCapturePlan | null;
  planDirty: boolean;
  planDrain: Promise<void> | null;
  folder: LocalFolderRecord | null;
  pendingFolder: LocalFolderRecord | null;
  offlineRetention: OfflinePhotoRetention | null;
}
interface ClosedCapturePlan {
  readonly start: CapturePlanStart;
  readonly reading: CaptureTimeReading | null;
  receipt: CapturePlanEventReceipt | null;
  notify?: () => void;
}
function acknowledgeStop(stop: ClosedCapturePlan | null, receipt: CapturePlanEventReceipt) {
  if (!stop || receipt.kind !== "stop" || receipt.planId !== stop.start.planId) return;
  if (receipt.verification === "verified" && receipt.occurredAt !== stop.reading?.capturedAt) return;
  stop.receipt = receipt;
  stop.notify?.();
}
export type ResumeCaptureAfterRejectedEnd = () => Promise<boolean>;
export interface CaptureDeliveryScope {
  readonly currentGrant: () => DeliveryGrant | null;
  readonly signal: AbortSignal;
}
interface Options {
  readonly auth: AuthSource;
  readonly study: StudySource;
  readonly video: HTMLVideoElement;
  readonly runtime?: CaptureWorkspaceRuntime;
  readonly available?: boolean;
  readonly requirePlanPolicy?: boolean;
  readonly deliverEvidence?: boolean;
  readonly deliverPlanEvents?: boolean;
  /** Explicit migration mode; prepare/storage failure is blocked and never falls back to raw HTTP. */
  readonly intervalSync?: boolean;
  readonly automaticCapture?: boolean;
  readonly onCaptureAcknowledged?: (event: CaptureAcknowledgement, scope: CaptureDeliveryScope) => void;
  /** SPEC-018-WI-05: 판독 결과를 기기에 저장한 뒤 알린다(감독관 1분 최신 상태 보고용). 저장·전송 동작은 바꾸지 않는다. */
  readonly onObservation?: OnObservation;
}
const sameDeliveryOwner = (a: DeliveryOwner | null, b: DeliveryOwner | null) => a === null || b === null ? a === b
  : ["accountId", "facilityId", "studentId", "deviceId"].every(key => a[key as keyof DeliveryOwner] === b[key as keyof DeliveryOwner]);
const issueCode = (e: unknown) => {
  const code = e && typeof e === "object" && "code" in e ? e.code : e instanceof Error ? e.message : null;
  return typeof code === "string" && /^[a-z_]{1,64}$/.test(code) ? code : "setup_failed";
};
async function hasFolderWritePermission(folder: LocalFolderRecord): Promise<boolean> {
  try { return await folder.handle.queryPermission({ mode: "readwrite" }) === "granted"; }
  catch { return false; }
}

/** Host authority and resources are separate: pausing a session does not erase its durable metadata. */
export class CaptureWorkspaceController {
  private readonly runtime: CaptureWorkspaceRuntime;
  private state: CaptureWorkspaceSnapshot = Object.freeze({ phase: "idle", visible: false, issue: null, folder: "missing", camera: "idle",
    protocol: emptyProtocol, planPolicy: null, producer: emptyProducer, delivery: emptyDelivery, analysis: emptyAnalysis, interval: null, canPrepareCamera: false, canCapture: false, renewingCapture: false, cadenceMs: null, localSaved: 0, skipped: 0, lastPhoto: "none" });
  private readonly listeners = new Set<() => void>();
  private readonly unsubscribe: (() => void)[] = [];
  private disposed = false;
  private syncing = false;
  private updatingResources = false;
  private waitingForEndStop = false;
  private endStopTask: Promise<ResumeCaptureAfterRejectedEnd | null> | null = null;
  private stopGeneration = 0;
  private available: boolean;
  private pageHidden = false;
  private owner: DeliveryOwner | null = null;
  private identity: string | null = null;
  private authorityKey: string | null = null;
  private epoch = 0;
  private operation = 0;
  private setup: Promise<boolean> | null = null;
  private prepareCaptureAfterRestore = false;
  private abort: AbortController | null = null;
  private resources: Resources | null = null;
  private connectionKey: string | null = null;
  private connection: DeviceConnectionView | null = null;
  private captureAuthorityBinding: CaptureSessionBinding | null = null;
  private renewalAttempt: CaptureRenewal | null = null;
  private connectionDeadline = -Infinity;
  private refreshTimer: unknown = null;
  private folderOperation = 0;
  private startAttempt: symbol | null = null;
  private automaticTask: Promise<void> | null = null;
  private automaticRetryAt = -Infinity;
  private setupRetryTimer: unknown = null;
  constructor(private readonly options: Options) {
    this.runtime = options.runtime ?? browserRuntime();
    this.available = options.available ?? (typeof document === "undefined" || document.visibilityState !== "hidden" && navigator.onLine);
    this.unsubscribe.push(options.auth.subscribe(() => this.synchronize()), options.study.subscribe(() => this.synchronize()),
      options.study.subscribeBeforeLeaseRenewal(signal => this.closeBeforeLeaseRenewal(signal)));
    if (options.available === undefined && typeof document !== "undefined" && typeof window !== "undefined") {
      const update = () => this.setAvailable(!this.pageHidden && !documentHidden() && navigator.onLine);
      const hide = () => { this.pageHidden = true; update(); };
      const show = () => { this.pageHidden = false; update(); };
      document.addEventListener("visibilitychange", update); window.addEventListener("online", update); window.addEventListener("offline", update);
      window.addEventListener("pagehide", hide); window.addEventListener("pageshow", show);
      this.unsubscribe.push(() => {
        document.removeEventListener("visibilitychange", update); window.removeEventListener("online", update); window.removeEventListener("offline", update);
        window.removeEventListener("pagehide", hide); window.removeEventListener("pageshow", show);
      });
    }
    this.synchronize();
  }
  async findLocalPhoto(evidenceId: string): Promise<FindLocalPhotoResult> {
    const resources = this.resources;
    if (!resources || !this.resourceCurrent(resources) || !this.grant() || !this.currentPhotoOwner(resources.owner)) {
      return { status: "failed", reason: "unauthorized" };
    }
    const signal = resources.grantAbort.signal;
    const result = await resources.store.find(evidenceId, signal);
    return !signal.aborted && this.resourceCurrent(resources) && this.grant() && this.currentPhotoOwner(resources.owner)
      ? result
      : { status: "failed", reason: "cancelled" };
  }
  async readRelayPhoto(offer: LocalPhotoRelayOffer, consume: (bytes: Uint8Array<ArrayBuffer>, signal: AbortSignal, image?: LocalPhotoRelayImage) => Promise<void>,
    signal: AbortSignal): Promise<ReadLocalPhotoResult> {
    const resources = this.resources;
    const scope = this.captureDeliveryScope();
    const current = scope?.currentGrant();
    if (!resources || !scope || !current || !sameOwner(offer, current.owner)) {
      return { status: "failed", reason: "unauthorized" };
    }
    const combined = AbortSignal.any([scope.signal, signal]);
    return resources.store.readRelay(offer, (bytes, image) => consume(bytes, combined, image), combined);
  }
  getSnapshot = (): CaptureWorkspaceSnapshot => this.state;
  subscribe = (listener: () => void): (() => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  private publish(update: Partial<CaptureWorkspaceSnapshot>): void {
    if (this.disposed) return;
    this.state = Object.freeze({ ...this.state, ...update });
    for (const listener of this.listeners) { try { listener(); } catch { /* A view cannot grant capture authority. */ } }
  }
  private nextId(): string { const value = this.runtime.nextId(); if (!isServiceId(value)) throw new Error("invalid_input"); return value; }
  private connectionAvailable(): boolean {
    const state = this.options.study.getSnapshot();
    return this.available && state.phase === "connected" && state.connection?.status === "connected"
      && this.runtime.monotonicNow() < this.connectionDeadline;
  }
  private grant(): DeliveryGrant | null {
    const auth = this.options.auth.getSnapshot();
    return !this.disposed && this.owner && this.identity && auth.phase === "signed_in" && auth.session?.accountId === this.owner.accountId
      && this.connectionAvailable() ? { owner: this.owner, epoch: String(this.epoch) } : null;
  }
  captureDeliveryScope(): CaptureDeliveryScope | null {
    const r = this.resources;
    const grant = this.grant();
    if (!r || !grant || !this.resourceCurrent(r) || !this.currentPhotoOwner(grant.owner)) return null;
    const signal = r.grantAbort.signal;
    return Object.freeze({ signal, currentGrant: () => {
      if (signal.aborted || !this.resourceCurrent(r)) return null;
      const current = this.grant();
      return current?.epoch === grant.epoch && sameDeliveryOwner(current.owner, grant.owner)
        && this.currentPhotoOwner(current.owner) ? current : null;
    } });
  }
  private binding(): CaptureSessionBinding | null {
    if (!this.grant()) return null;
    const binding = this.options.study.captureBinding();
    return binding && this.owner && sameOwner(this.owner, binding) ? binding : null;
  }
  private resourceCurrent(r: Resources): boolean { return !this.disposed && this.resources === r && sameDeliveryOwner(this.owner, r.owner); }
  private authenticatedPhotoOwner(owner: DeliveryOwner) {
    const auth = this.options.auth.getSnapshot(), host = this.options.study.getSnapshot(), session = auth.session;
    const member = host.memberships.find(m => m.membershipId === host.selectedMembershipId && m.role === "student"
      && m.facilityId === owner.facilityId && m.studentId === owner.studentId);
    const identity = member && session ? JSON.stringify([session.accountId, session.authenticatedAt, member.membershipId, member.facilityId, member.studentId]) : null;
    return sameDeliveryOwner(this.owner, owner) && auth.phase === "signed_in" && session?.accountId === owner.accountId
      && Date.parse(session.expiresAt) > this.runtime.timer.now() && identity === this.identity
      && session.memberships.some(m => m.membershipId === member?.membershipId && m.role === "student" && m.facilityId === owner.facilityId && m.studentId === owner.studentId)
      ? { facilityId: owner.facilityId, studentId: owner.studentId, deviceId: owner.deviceId } : null;
  }
  private currentPhotoOwner(owner: DeliveryOwner) {
    const connection = this.options.study.getSnapshot().connection;
    return connection && sameOwner(connection, owner) ? this.authenticatedPhotoOwner(owner) : null;
  }
  private offlineRetention(r: Resources): OfflinePhotoRetention | null {
    const proof = r.offlineRetention, host = this.options.study.getSnapshot();
    return browserOffline() && this.resourceCurrent(r) && proof && r.folder === proof.folder
      && this.state.folder === "ready" && host.phase === "disconnected" && host.connection === null && host.issue === null
      ? proof : null;
  }
  async cleanupOfflinePhotos(): Promise<void> {
    const r = this.resources;
    if (r && this.offlineRetention(r)) await r.maintenance.run();
  }
  private usablePolicy(r: Resources, stream: CaptureStreamBinding | null) {
    const policy = r.planPolicy?.activePolicy();
    return policy && stream && sameBinding(policy, stream) && policy.captureStreamId === stream.captureStreamId
      && policy.bindingRevision === stream.bindingRevision && policy.capture.mimeType === r.settings.capture.mimeType ? policy : null;
  }
  private updateResources(r: Resources): void {
    if (!this.resourceCurrent(r) || this.updatingResources) return;
    this.updatingResources = true;
    try {
      const offline = browserOffline(), host = this.options.study.getSnapshot(), proof = r.offlineRetention;
      const folder = this.state.folder === "ready" ? r.folder : null;
      if (!offline && this.grant() && folder && host.connection && host.issue === null) {
        r.offlineRetention = { folder, checkedAt: this.runtime.timer.now(), registrationRevision: host.connection.registrationRevision };
      } else if (proof && (folder !== proof.folder || host.issue !== null
        || (host.phase !== "connected" && host.phase !== "disconnected")
        || (host.connection && host.connection.registrationRevision !== proof.registrationRevision)
        || (!offline && !this.pageHidden && !documentHidden()))) {
        r.offlineRetention = null;
      }
      const protocol = r.protocol.getSnapshot(), producer = r.producer.getSnapshot(), camera = r.camera.getState();
      const binding = this.binding(), stream = r.protocol.activeBinding();
      const canPrepareCamera = !!binding && !this.waitingForEndStop && !this.renewalAttempt && camera.status !== "starting";
      const policy = this.usablePolicy(r, stream);
      const canCapture = !this.waitingForEndStop && !!binding && !!stream && sameBinding(binding, stream) && this.state.folder === "ready" && camera.status === "ready"
        && (!(this.options.requirePlanPolicy || this.options.intervalSync) || !!policy)
        && (!r.interval || ["ready", "sending"].includes(r.interval.getSnapshot().phase));
      const running = producer.phase === "running" || producer.phase === "acquiring";
      if (running && (!canCapture || producer.streamId !== stream?.captureStreamId)) r.producer.stop("readiness_changed");
      const policyState = r.planPolicy?.getSnapshot();
      this.publish({ protocol, cadenceMs: policy?.capture.cadenceMs ?? r.settings.capture.cadenceMs, planPolicy: policyState ? policyState.phase === "ready" && !policy ? "blocked" : policyState.phase : null,
        producer: r.producer.getSnapshot(), renewingCapture: this.renewalAttempt?.resume ?? false, camera: r.camera.getState().status, delivery: r.dispatcher.getSnapshot(), analysis: r.analysis.getSnapshot(), interval: r.interval?.getSnapshot() ?? null, canPrepareCamera, canCapture });
    } finally { this.updatingResources = false; }
  }
  private clearResources(resetEvidence = false): void {
    const r = this.resources; this.resources = null;
    if (this.refreshTimer !== null) this.runtime.timer.clear(this.refreshTimer); this.refreshTimer = null;
    if (!r) return;
    r.grantAbort.abort();r.interval?.suspendPhotos();
    if (resetEvidence) r.evidence?.reset();
    else r.evidence?.interrupt();
    for (const remove of r.disposeSubscriptions) remove();
    r.producer.stop("workspace_changed"); r.analysis.destroy(); r.camera.stop(); r.planPolicy?.destroy(); r.protocol.destroy(); r.dispatcher.stop(); r.transport.cancelPending();
    // STOP and the real producer frame/file/consume barrier belong to these old resources.
    // A failed journal cannot skip draining either the producer or the independent photo worker.
    void r.producer.whenPlanSettled().catch(()=>{}).then(() => r.producer.whenWorkSettled?.()).catch(()=>{}).then(async () => {
      try { if (r.interval) await r.interval.seal(true); }
      catch { /* Failed local finalization stays distinct from a server receipt. */ }
      finally { try{r.plans.close();}finally{try{await r.interval?.close();}finally{if(r.interval)r.photos.close();}} }
    }).catch(()=>{/* Every independent teardown was attempted; no receipt is synthesized. */});
    r.maintenance.stop(); if(!r.interval)r.photos.close(); r.delivery.close();
  }
  private invalidateSetup(): void {
    this.startAttempt = null;
    if (this.setupRetryTimer !== null) this.runtime.timer.clear(this.setupRetryTimer);
    this.setupRetryTimer = null;
    this.automaticRetryAt = -Infinity;
    this.operation++; this.abort?.abort(); this.abort = null; this.setup = null; this.runtime.settings.cancelPending(); this.folderOperation++;
    this.prepareCaptureAfterRestore = false;
    if (!this.resources && this.state.phase === "preparing") this.publish({ phase: "idle" });
    if (this.state.folder === "choosing") this.publish({ folder: this.resources?.folder ? "permission_required" : "missing", canCapture: false });
  }
  private synchronize(restoreDelivery = true): void {
    if (this.disposed || this.syncing) return;
    this.syncing = true;
    try {
      const auth = this.options.auth.getSnapshot(), host = this.options.study.getSnapshot();
      const membership = auth.phase === "signed_in" && auth.session ? host.memberships.find(m => m.membershipId === host.selectedMembershipId
        && m.role === "student" && m.studentId !== null && auth.session!.memberships.some(a => a.membershipId === m.membershipId
          && a.role === "student" && a.facilityId === m.facilityId && a.studentId === m.studentId)) : null;
      // Revalidation suspends the grant while keeping the receipt journal available for the same login.
      const revalidating = auth.phase === "checking" && !!this.resources?.evidence;
      if (revalidating && this.resources) this.resources.offlineRetention = null;
      const identity = revalidating ? this.identity
        : membership && auth.session ? JSON.stringify([auth.session.accountId, auth.session.authenticatedAt, membership.membershipId, membership.facilityId, membership.studentId]) : null;
      let nextOwner = revalidating ? this.owner : null;
      if (identity && membership && auth.session) {
        const conn = host.connection;
        if (conn && conn.facilityId === membership.facilityId && conn.studentId === membership.studentId)
          nextOwner = Object.freeze({ accountId: auth.session.accountId, facilityId: conn.facilityId, studentId: conn.studentId, deviceId: conn.deviceId });
        else if (identity === this.identity) nextOwner = this.owner;
      }
      const changed = identity !== this.identity || !sameDeliveryOwner(nextOwner, this.owner);
      if (changed) {
        this.identity = identity; this.owner = nextOwner; this.epoch++; this.authorityKey = null;
        this.renewalAttempt = null;
        this.invalidateSetup(); this.clearResources(true);
        this.publish({ phase: nextOwner ? "idle" : "unavailable", issue: null, folder: "missing", camera: "idle", protocol: emptyProtocol, planPolicy: null,
          producer: emptyProducer, delivery: emptyDelivery, analysis: emptyAnalysis, interval: null, canPrepareCamera: false, canCapture: false, renewingCapture: false, cadenceMs: null, localSaved: 0, skipped: 0, lastPhoto: "none" });
      }
      const conn = host.connection;
      const connectionKey = conn && host.phase === "connected" ? JSON.stringify([conn.deviceId, conn.registrationRevision, conn.connectionRevision, conn.checkedAt, conn.expiresAt]) : null;
      const continuousRenewal = connectionKey !== this.connectionKey && !changed
        && this.runtime.monotonicNow() < this.connectionDeadline && extendsConnection(this.connection, conn);
      this.connection = connectionKey ? conn : null;
      if (connectionKey !== this.connectionKey) {
        this.connectionKey = connectionKey;
        const duration = conn ? Date.parse(conn.expiresAt) - Date.parse(conn.checkedAt) : 0;
        this.connectionDeadline = connectionKey && Number.isFinite(duration) && duration > 0 ? this.runtime.monotonicNow() + duration : -Infinity;
      }
      const binding = this.binding();
      const authorityKey = this.grant() ? JSON.stringify([connectionKey, binding]) : null;
      if (authorityKey !== this.authorityKey) {
        const resumed = this.authorityKey === null && authorityKey !== null;
        const r = this.resources;
        const renewal = this.renewalAttempt;
        const renew = r && renewal?.phase === "closing_plan" && renewal.resume && continuousRenewal && authorityKey !== null
          && sameBinding(binding, this.captureAuthorityBinding) ? renewal : null;
        if (renew) renew.phase = "restarting";
        this.renewalAttempt = renew;
        this.authorityKey = authorityKey;
        this.captureAuthorityBinding = binding;
        this.epoch++;
        this.invalidateSetup();
        if (r) {
          r.producer.stop("authority_changed");
          r.grantAbort.abort(); r.interval?.suspendPhotos(); r.grantAbort = new AbortController();
          r.analysis.stop(); if ((renewal && !renew) || !this.grant()) r.camera.stop();
          r.protocol.refresh(); r.dispatcher.refresh();
          if (resumed) this.wakeEvidence(r);
          void this.reconcilePlans(r);
          if (renew) void this.continueCapture(r, renew);
        }
      }
      this.publish({ visible: !!membership, phase: this.resources ? "ready" : this.setup ? "preparing" : this.state.phase });
      if (this.resources) {
        this.updateResources(this.resources);
        this.runAutomaticCapture(this.resources);
      } else if (restoreDelivery && (this.options.deliverEvidence || this.options.deliverPlanEvents || this.options.intervalSync || this.options.automaticCapture)
        && this.grant() && !this.setup && this.setupRetryTimer === null) void this.prepareWorkspace(false);
    } finally { this.syncing = false; }
  }
  setAvailable(available: boolean): void { if (this.disposed || this.available === available) return; this.available = available; this.synchronize(); }
  /** Explicit preparation, no camera or folder prompt. */
  prepare(): Promise<boolean> {
    this.synchronize(false);
    return this.prepareWorkspace(true);
  }
  private prepareWorkspace(prepareCapture: boolean): Promise<boolean> {
    if (this.disposed || !this.grant() || !this.owner) return Promise.resolve(false);
    if (this.setup) {
      this.prepareCaptureAfterRestore ||= prepareCapture;
      return this.setup;
    }
    if (this.resources) return prepareCapture ? this.prepareProtocol(this.resources) : this.prepareIntervalRecovery(this.resources);
    this.prepareCaptureAfterRestore = prepareCapture;
    const owner = this.owner, operation = ++this.operation, epoch = this.epoch, abort = new AbortController(); this.abort = abort;
    const current = () => !this.disposed && operation === this.operation && epoch === this.epoch && !!this.grant() && sameDeliveryOwner(owner, this.owner);
    const task = Promise.resolve().then(async () => {
      let photos: PhotoIndex | null = null, delivery: DeliveryStore | null = null, plans: CapturePlanJournal | null = null, details: StudyDetailStore | null = null, photoJournal:IntervalEvidenceJournal|null=null, photoIssue:string|null=null;
      try {
        if (!current()) return false;
        const raw = await this.runtime.settings.read({ schemaVersion: 1, facilityId: owner.facilityId, studentId: owner.studentId, deviceId: owner.deviceId }, abort.signal);
        if (!current()) return false;
        const checked = validateStudentCaptureSettingsResult(raw);
        if (!checked.ok) throw new Error("invalid_response");
        if (checked.value.status !== "ready") throw new Error(checked.value.reason);
        const settings = checked.value.settings;
        if (!sameOwner(settings, owner)) throw new Error("invalid_response");
        const hash = await this.runtime.digestOwner(owner); if (!current()) return false;
        if (!/^[a-f0-9]{64}$/.test(hash)) throw new Error("invalid_input");
        photos = await this.runtime.openPhotos(`rhv-photos-v1-${hash}`); if (!current()) { photos.close(); return false; }
        delivery = await this.runtime.openDelivery(`${this.options.intervalSync ? "rhv-interval-control-v1" : "rhv-delivery-v1"}-${hash}`, settings); if (!current()) { photos.close(); delivery.close(); return false; }
        plans = await this.runtime.openPlans(`${this.options.intervalSync ? "rhv-interval-plans-v1" : "rhv-capture-plans-v1"}-${hash}`);
        if (!current()) { photos.close(); delivery.close(); plans.close(); return false; }
        if (this.options.intervalSync) {
          if (!this.runtime.openStudyDetails || !this.runtime.createIntervalTransport) throw new Error("interval_storage_unavailable");
          details = await this.runtime.openStudyDetails(`rhv-study-details-v1-${hash}`);
          if (!current()) { photos.close(); delivery.close(); plans.close(); details.close(); return false; }
        }
        if(details&&(this.runtime.openIntervalEvidenceJournal||this.runtime.createIntervalEvidenceTransport)) {
          try {
            if(!this.runtime.openIntervalEvidenceJournal||!this.runtime.createIntervalEvidenceTransport)throw new Error("interval_evidence_storage_unavailable");
            photoJournal=await this.runtime.openIntervalEvidenceJournal(`rhv-interval-evidence-v1-${hash}`);
          }catch{photoIssue="interval_evidence_storage_unavailable";}
          if(!current()){photos.close();delivery.close();plans.close();details.close();photoJournal?.close();return false;}
        }
        this.install(owner, settings, photos, delivery, plans, details, parseInt(hash.slice(0, 8), 16) % 60_000,photoJournal,photoIssue); photos = null; delivery = null; plans = null; details = null; photoJournal=null;
        const r = this.resources!;
        await this.restoreFolder(r); if (!current() || !this.resourceCurrent(r)) return false;
        void this.refreshEvidence(r);
        await this.reconcilePlans(r); if (!current() || !this.resourceCurrent(r)) return false;
        if (!this.prepareCaptureAfterRestore) {
          const recovered = await this.prepareIntervalRecovery(r);
          if (!current() || !this.resourceCurrent(r)) return false;
          if (!this.prepareCaptureAfterRestore) return recovered;
        }
        await r.dispatcher.flush(); if (!current() || !this.resourceCurrent(r)) return false;
        return await this.prepareProtocol(r);
      } catch (error) {
        photos?.close(); delivery?.close(); plans?.close(); details?.close();photoJournal?.close();
        if (current()) {
          this.clearResources();
          const issue = issueCode(error);
          this.publish({ phase: "error", issue, canCapture: false, camera: "idle", folder: "missing", protocol: emptyProtocol, planPolicy: null, producer: emptyProducer, delivery: emptyDelivery, analysis: emptyAnalysis });
          if (this.options.automaticCapture && ["unauthorized", "unauthenticated", "device_denied",
            "network_error", "timeout", "temporarily_unavailable", "dependency_failure", "csrf_rejected"].includes(issue)) {
            this.setupRetryTimer = this.runtime.timer.set(() => {
              this.setupRetryTimer = null;
              this.synchronize();
            }, 5_000);
          }
        }
        return false;
      } finally {
        if (this.setup === task) {
          this.setup = null; this.abort = null; this.prepareCaptureAfterRestore = false;
          if (this.resources) this.publish({ phase: "ready" });
        }
      }
    });
    this.setup = task; this.publish({ phase: "preparing", issue: null }); return task;
  }
  private install(owner: DeliveryOwner, settings: StudentCaptureSettings, photos: PhotoIndex, delivery: DeliveryStore, plans: CapturePlanJournal, details: StudyDetailStore | null, sendOffsetMs: number,photoJournal:IntervalEvidenceJournal|null,photoIssue:string|null): void {
    const rollback: (() => void)[] = [];
    let installed: Resources | null = null;
    try {
    const runtime = this.runtime, transport = runtime.createTransport();
    rollback.push(() => transport.cancelPending());
    const locks = runtime.createLocks();
    const time = runtime.createTime({ wallNow: () => runtime.timer.now(), monotonicNow: runtime.monotonicNow, nextGeneration: () => this.nextId(), policy: settings.clock });
    const currentAuthority: CapturePlanPolicyControllerOptions["currentAuthority"] = () => {
      const binding = this.binding(); return binding && sameDeliveryOwner(this.owner, owner) ? { binding, accountId: owner.accountId, epoch: String(this.epoch) } : null;
    };
    const protocol = runtime.createProtocol({ transport, timeSource: time, nextId: () => this.nextId(), currentAuthority });
    rollback.push(() => protocol.destroy());
    let planPolicy: CapturePlanPolicyController | null = null;
    if (this.options.requirePlanPolicy || this.options.intervalSync) {
      if (!runtime.createPlanPolicyTransport) throw new Error("plan_policy_unavailable");
      const policyTransport = runtime.createPlanPolicyTransport();
      planPolicy = new CapturePlanPolicyController({ transport: policyTransport, timeSource: time, currentAuthority,
        currentStream: () => protocol.activeBinding(), nextId: () => this.nextId() });
      const ownedPolicy = planPolicy;
      rollback.push(() => ownedPolicy.destroy());
    }
    // Legacy raw evidence remains separate from compact interval permit delivery.
    const evidence = !this.options.intervalSync && this.options.deliverEvidence && runtime.createEvidenceTransport && runtime.evidenceStorage
      ? new StudentEvidenceWorkspace({
        delivery, photos, transport: runtime.createEvidenceTransport(), pendingStorage: runtime.evidenceStorage,
        currentGrant: () => {
          const pass = r.evidencePass;
          if (!pass || (pass.folder && (r.folder !== pass.folder || this.state.folder !== "ready"))) return null;
          return pass.scope.currentGrant();
        },
        sessionScope: () => this.resourceCurrent(r) ? this.identity : null,
        online: () => this.connectionAvailable(), now: () => runtime.timer.now(),
        registrationLimit: evidenceRegistrationsPerRefresh,
      }) : null;
    if (evidence) rollback.push(() => evidence.interrupt());
    const photoPorts: LocalPhotoStorePorts = { index: photos, locks, clock: runtime.timer,
      currentOwner: () => this.currentPhotoOwner(owner), authorizeRequest: async () => false, freeBytes: async () => null };
    let intervalCoordinator:IntervalPhotoCoordinator|null=null;
    const store = runtime.createStore({ ...photoPorts,
      authorizeSelection:async selection=>{
        const folder=r.folder,grant=this.resourceCurrent(r)?this.grant():null;
        if(!intervalCoordinator||!grant||!folder||this.state.folder!=="ready"||!await hasFolderWritePermission(folder))return false;
        return this.resourceCurrent(r)&&r.folder===folder&&this.state.folder==="ready"&&this.grant()?.epoch===grant.epoch&&intervalCoordinator.authorizeSelection(selection);
      },
      authorizeRequest: async request => {
        const pass = r.evidencePass, folder = pass?.folder;
        if (!evidence || !pass || !folder || this.state.folder !== "ready" || r.folder !== folder
            || !pass.scope.currentGrant() || !await hasFolderWritePermission(folder)) return false;
        return r.evidencePass === pass && evidence.authorizeRequest(request);
      } });
    const camera = runtime.createCamera({ video: this.options.video, mimeType: settings.capture.mimeType, ...settings.camera, timeReader: time });
    rollback.push(() => camera.stop());
    const behavior = runtime.createBehaviorModel();
    rollback.push(() => behavior.destroy());
    const interval = details ? new StudentIntervalController({ owner, store: details, transport: runtime.createIntervalTransport!(),
      timer: runtime.timer, policy: settings.delivery, nextId: () => this.nextId(), sendOffsetMs, locks,
      currentGrant: () => this.resourceCurrent(r) ? this.grant() : null, storage: runtime.inspectStudyStorage,
      settledThrough: (planId,cutoff) => producer.settledThrough?.(planId,cutoff) ?? false,
      candidates:runtime.intervalEvidenceCandidates,photoIssue,
      createPhotos:photoJournal&&runtime.createIntervalEvidenceTransport?(acknowledged,publish)=>{
        let photoTransport:IntervalEvidenceTransport|null=null;
        try {
        photoTransport=runtime.createIntervalEvidenceTransport!();
        const options:IntervalEvidenceCoordinatorOptions={transport:photoTransport,journal:photoJournal,photos:store,
          currentGrant:()=>this.resourceCurrent(r)?this.grant():null,online:()=>this.resourceCurrent(r)&&this.connectionAvailable(),now:()=>runtime.timer.now()};
        intervalCoordinator=runtime.createIntervalEvidenceCoordinator?.(options)??new IntervalEvidenceCoordinator(options);
        return new AcknowledgedIntervalPhotoPass({coordinator:intervalCoordinator,acknowledged,publish,
          currentGrant:options.currentGrant,now:options.now,retryMs:Math.max(1000,settings.delivery.retryDelayMs),closeJournal:()=>photoJournal.close(),
          folderReady:async()=>{const folder=r.folder;if(!this.resourceCurrent(r)||!this.grant()||!folder||this.state.folder!=="ready")return false;
            const permitted=await hasFolderWritePermission(folder);if(!permitted&&this.resourceCurrent(r)&&r.folder===folder){this.publish({folder:"permission_required",canCapture:false});this.updateResources(r);}return permitted&&this.resourceCurrent(r)&&r.folder===folder&&this.state.folder==="ready";}});
        }catch{photoTransport?.cancelPending();intervalCoordinator?.cancelPending();intervalCoordinator=null;photoJournal.close();publish({phase:"failed",stored:0,pending:0,failed:0,issue:"interval_evidence_storage_unavailable"});return null;}
      }:undefined }) : null;
    if (interval) rollback.push(() => { void interval.close(); });
    const analysisStore: AnalysisPersistence = details ? createStudyDetailPersistence(details) : delivery;
    const analysis = new StudentAnalysisPipeline({ behavior, focus: null, timer: runtime.timer,
      store: analysisStore, onObservation: this.options.onObservation,
      analysisTimeoutMs: settings.capture.processingTimeoutMs, nextId: () => this.nextId(),
      omitRawPhotoReferences: !this.options.deliverEvidence,
      currentAuthority: () => {
        const grant = this.grant(), binding = this.binding(), stream = protocol.activeBinding();
        return this.resourceCurrent(r) && grant && binding && stream && sameBinding(binding, stream)
          ? { owner, epoch: `${grant.epoch}:${stream.captureStreamId}`, binding } : null;
      },
      onCaptureQueued: produced => {
        if (!this.resourceCurrent(r)) return;
        this.publish({ lastPhoto: produced.local.status === "stored" ? "stored" : "failed",
          localSaved: this.state.localSaved + (produced.local.status === "stored" ? 1 : 0), issue: produced.local.status === "failed" ? produced.local.reason : null });
        interval?.detailCommitted(false);
        if (!interval && this.grant()) void dispatcher.flush();
      },
    });
    rollback.push(() => analysis.destroy());
    const producer = runtime.createProducer({ camera, store, locks, clock: runtime.timer,
      timer: { monotonicNow: runtime.monotonicNow, set: runtime.timer.set, clear: runtime.timer.clear },
      currentBinding: () => {
        if (!this.resourceCurrent(r) || this.state.folder !== "ready" || camera.getState().status !== "ready") return null;
        const binding = this.binding(), stream = protocol.activeBinding();
        if (!binding || !stream || !sameBinding(binding, stream)) return null;
        const { phase, streamId } = producer.getSnapshot();
        if ((phase === "acquiring" || phase === "running") && streamId !== stream.captureStreamId) return null;
        return binding;
      }, nextId: () => this.nextId(),
      consume: async (produced, signal, remainingProcessingMs) => {
        if (!this.resourceCurrent(r) || signal.aborted || !sameOwner(produced.capture, owner) || !sameBinding(produced.run.binding, this.binding())) return;
        try {
          const before = analysis.getSnapshot().analysisQueued;
          await analysis.consume(produced, signal, remainingProcessingMs);
          if (!this.resourceCurrent(r) || signal.aborted || !sameBinding(produced.run.binding, this.binding())) return;
          if (interval && analysis.getSnapshot().analysisQueued > before) interval.detailCommitted(true);
          else if (this.grant()) void dispatcher.flush();
        } catch (error) {
          if (this.resourceCurrent(r)) { producer.stop("delivery_queue_failed"); this.publish({ issue: issueCode(error), lastPhoto: "failed" }); }
          throw error;
        }
      }, onEvent: event => this.event(r, event),
    });
    rollback.push(() => producer.stop("setup_failed"));
    if ((this.options.deliverPlanEvents || this.options.intervalSync) && typeof transport.plan !== "function") throw new Error("plan_delivery_unavailable");
    const dispatcher = runtime.createDispatcher({ store: delivery, transport,
      currentGrant: () => this.resourceCurrent(r) ? this.grant() : null,
      onCaptureAcknowledged: event => {
        const scope = this.captureDeliveryScope(), current = scope?.currentGrant();
        if (scope && current && current.epoch === event.grant.epoch && sameDeliveryOwner(current.owner, event.grant.owner)) {
          if (event.receipt.associationStatus === "matched" && event.receipt.submission.imageRef) {
            r.evidenceScanRequested = true;
            void this.refreshEvidence(r, scope);
          }
          this.options.onCaptureAcknowledged?.(event, scope);
        }
      },
      onPlanAcknowledged: (grant, receipt) => {
        const current = this.resourceCurrent(r) ? this.grant() : null;
        if (current && current.epoch === grant.epoch && sameDeliveryOwner(current.owner, grant.owner)) {
          acknowledgeStop(r.lastStop, receipt);
        }
      },
      nextLeaseToken: () => this.nextId(), timer: runtime.timer, pollMs: settings.delivery.pollMs });
    rollback.push(() => dispatcher.stop());
    const maintenance = runtime.maintenance({ cleanup: async signal => {
      const proof = this.offlineRetention(r);
      if (!proof) throw new Error("unauthorized");
      // The offline proof authorizes only deletion from the folder verified in this live page.
      const eligible = (row: LocalPhotoRecord | null) => row !== null && row.folderId === proof.folder.folderId
        && row.storedAt !== null && Date.parse(row.storedAt) <= proof.checkedAt;
      const cleanupStore = runtime.createStore({ ...photoPorts, currentOwner: () => {
        const photoOwner = this.authenticatedPhotoOwner(owner);
        if (!photoOwner) r.offlineRetention = null;
        return photoOwner && this.offlineRetention(r) === proof ? photoOwner : null;
      }, index: {
        ...photos,
        list: async () => (await photos.list()).filter(eligible),
        get: async id => { const row = await photos.get(id); return eligible(row) ? row : null; },
        getFolder: async id => {
          if (id !== proof.folder.folderId) return null;
          const folder = await photos.getFolder(id);
          if (!folder || !sameOwner(folder.owner, proof.folder.owner)) return null;
          return folder.handle === proof.folder.handle || await folder.handle.isSameEntry?.(proof.folder.handle) ? folder : null;
        },
      } });
      return cleanupStore.cleanup(signal);
    } }, () => {
      if (this.resourceCurrent(r)) this.publish({ issue: "cleanup_failed" });
    });
    rollback.push(() => maintenance.stop());
    const r: Resources = { owner, settings, photos, delivery, plans, time, transport, protocol, planPolicy, camera, producer, dispatcher, analysis, maintenance, evidence, interval, store, folder: null, pendingFolder: null, offlineRetention: null, disposeSubscriptions: [], grantAbort: new AbortController(), evidencePass: null, nextEvidencePoll: -Infinity, lastEvidenceScan: -Infinity, evidenceScanRequested: true, activePlan: null, lastStop: null, planDirty: true, planDrain: null };
    installed = r; this.resources = r;
    const subscriptions = r.disposeSubscriptions as (() => void)[];
    for (const source of [camera, protocol, producer, dispatcher, analysis, ...(planPolicy ? [planPolicy] : []), ...(interval ? [interval] : [])] as Source<unknown>[]) {
      const remove = source.subscribe(() => this.updateResources(r)); subscriptions.push(remove); rollback.push(remove);
    }
    this.publish({ phase: "ready", issue: null, cadenceMs: settings.capture.cadenceMs });
    this.scheduleRefresh(r);
    } catch (error) {
      if (installed && this.resources === installed) {
        this.resources = null;
        if (this.refreshTimer !== null) { this.runtime.timer.clear(this.refreshTimer); this.refreshTimer = null; }
      }
      // Failed construction still owns each object already returned by its factory.
      // Store handles remain with prepare(), which closes them exactly once in its catch.
      for (const release of rollback.reverse()) { try { release(); } catch { /* Release all remaining resources. */ } }
      throw error;
    }
  }
  private scheduleRefresh(r: Resources): void {
    if (!this.resourceCurrent(r)) return;
    this.refreshTimer = this.runtime.timer.set(() => {
      this.refreshTimer = null; if (!this.resourceCurrent(r)) return;
      this.synchronize(); r.protocol.refresh(); r.dispatcher.refresh();
      void this.refreshEvidence(r);
      void this.reconcilePlans(r);
      void r.interval?.tick().catch(error => { if (this.resourceCurrent(r)) this.publish({ issue: issueCode(error) }); });
      this.updateResources(r); this.scheduleRefresh(r);
    }, Math.min(r.settings.delivery.pollMs, 1000));
  }
  private wakeEvidence(r: Resources): void {
    void r.interval?.retryPhotos().catch(()=>{});
    r.nextEvidencePoll = -Infinity;
    r.evidenceScanRequested = true;
    void this.refreshEvidence(r);
  }
  private async refreshEvidence(r: Resources, scope = this.captureDeliveryScope()): Promise<void> {
    const { evidence } = r;
    if (!evidence || !scope || !this.resourceCurrent(r) || r.evidencePass || !scope.currentGrant()) return;
    const folder = this.state.folder === "ready" ? r.folder : null;
    const now = this.runtime.monotonicNow();
    const sinceScan = now - r.lastEvidenceScan;
    const scanReferences = folder !== null && (sinceScan >= evidenceMetadataScanMs
      || (r.evidenceScanRequested && sinceScan >= evidenceTriggeredScanMinMs));
    const pollDue = now >= r.nextEvidencePoll;
    if (!scanReferences && !(pollDue && (folder || evidence.hasPendingReceipt()))) return;
    r.evidencePass = { scope, folder };
    const interrupt = () => evidence.interrupt();
    scope.signal.addEventListener("abort", interrupt, { once: true });
    try {
      if (folder) {
        const permitted = await hasFolderWritePermission(folder);
        if (!scope.currentGrant() || r.folder !== folder || this.state.folder !== "ready") return;
        if (!permitted) {
          r.evidencePass = { scope, folder: null };
          this.publish({ folder: "permission_required", canCapture: false });
          this.updateResources(r);
        }
      }
      const canAccessFolder = r.evidencePass.folder !== null;
      if (!canAccessFolder && !(pollDue && evidence.hasPendingReceipt())) return;
      if (canAccessFolder && scanReferences) {
        r.lastEvidenceScan = this.runtime.monotonicNow();
        r.evidenceScanRequested = false;
      }
      const result = await evidence.tick(r.store, {
        scanReferences: canAccessFolder && scanReferences,
        pollRequests: canAccessFolder && pollDue,
        recoverReceipt: pollDue,
      });
      if (result.outcomes.some(outcome => outcome.status === "local_unavailable")) r.evidenceScanRequested = true;
    } catch { /* Evidence is retried separately from capture, labels and plan delivery. */ }
    finally {
      scope.signal.removeEventListener("abort", interrupt);
      r.evidencePass = null;
      if (pollDue && !scope.signal.aborted) r.nextEvidencePoll = this.runtime.monotonicNow()
        + (evidence.hasPendingReceipt() ? evidenceReceiptRetryMs : evidenceIdlePollMs);
    }
  }
  private reconcilePlans(r: Resources): Promise<void> {
    if (!(this.options.deliverPlanEvents || this.options.intervalSync) || !this.resourceCurrent(r)) return Promise.resolve();
    if (r.planDrain) return r.planDrain;
    if (!r.planDirty) return Promise.resolve();
    const scope = this.captureDeliveryScope();
    if (!scope?.currentGrant()) return Promise.resolve();
    r.planDirty = false;
    const run = async () => {
      let wrote = false;
      try {
        const pending = await r.plans.pending(r.owner, r.settings.delivery.maxRecords);
        if (pending.length === r.settings.delivery.maxRecords) r.planDirty = true;
        for (const event of pending) {
          if (!scope.currentGrant()) { r.planDirty = true; return; }
          await r.delivery.enqueue("plan", r.owner, event);
          // Even if the grant changed while enqueue committed, only the old owner can use this row.
          await r.plans.markQueued(r.owner, event);
          wrote = true;
        }
      } catch (error) {
        r.planDirty = true;
        if (scope.currentGrant()) this.publish({ issue: issueCode(error) });
      } finally {
        r.planDrain = null;
        if (wrote && scope.currentGrant()) void r.dispatcher.flush();
      }
    };
    r.planDrain = Promise.resolve().then(run);
    return r.planDrain;
  }
  private event(r: Resources, event: CaptureProducerEvent): void {
    if (!this.resourceCurrent(r)) return;
    if (event.kind === "slot_skipped") this.publish({ skipped: this.state.skipped + event.count, issue: event.reason === "late" ? "capture_late" : event.reason });
    if (event.kind === "plan_stopped" && r.interval) {
      void r.producer.whenPlanSettled().then(() => r.producer.whenWorkSettled?.()).then(async () => {
        await r.interval?.seal(true);
        if (this.resourceCurrent(r) && this.grant()) await r.interval?.flush();
      }).catch(error => { if (this.resourceCurrent(r)) this.publish({ issue: issueCode(error) }); });
    }
    this.updateResources(r);
  }
  private async restoreFolder(r: Resources): Promise<void> {
    const rows = await r.photos.list(); if (!this.resourceCurrent(r)) return;
    const ids = [...new Set(rows.filter(row => sameOwner(row.ref, r.owner)).map(row => row.folderId))];
    for (const id of ids) {
      const folder = await r.photos.getFolder(id); if (!this.resourceCurrent(r)) return;
      if (!folder || !sameOwner(folder.owner, r.owner)) continue;
      const permitted = await hasFolderWritePermission(folder); if (!this.resourceCurrent(r)) return;
      r.folder = folder; this.publish({ folder: permitted ? "ready" : "permission_required" }); return;
    }
  }
  isStudyStartReady = (): boolean => !!this.resources && !this.setup && !!this.grant();
  /** Only the student's existing Start gesture may open the native folder dialog. */
  prepareStudyStart(): Promise<boolean> {
    if (!this.isStudyStartReady()) return Promise.resolve(false);
    if (this.state.folder === "ready") return Promise.resolve(true);
    return this.state.folder === "permission_required" ? this.grantFolderPermission() : this.chooseFolder();
  }
  async chooseFolder(): Promise<boolean> {
    const r = this.resources; if (!r || !this.resourceCurrent(r) || !this.grant()) return false;
    const operation = ++this.folderOperation, epoch = this.epoch;
    const current = () => this.resourceCurrent(r) && epoch === this.epoch && operation === this.folderOperation && !!this.grant();
    const renewing = this.renewalAttempt !== null;
    this.cancelCaptureContinuation();
    this.startAttempt = null;
    if (renewing) r.camera.stop();
    r.evidence?.interrupt();
    this.publish({ folder: "choosing", canCapture: false }); r.producer.stop("folder_changed");
    try {
      // Invoke the native chooser synchronously from the user gesture before the first await.
      const handle = await this.runtime.chooseFolder(); if (!current()) return false;
      const permission = await handle.queryPermission({ mode: "readwrite" }); if (!current()) return false;
      const folder = { folderId: this.nextId(), owner: { facilityId: r.owner.facilityId, studentId: r.owner.studentId, deviceId: r.owner.deviceId }, handle };
      if (permission !== "granted") { r.pendingFolder = folder; this.publish({ folder: "permission_required", issue: "permission_required" }); return false; }
      await r.photos.rememberFolder(folder); if (!current()) return false;
      r.folder = folder; r.pendingFolder = null; this.publish({ folder: "ready", issue: null }); this.updateResources(r);
      this.wakeEvidence(r); return true;
    } catch (error) { if (current()) this.publish({ folder: r.folder ? "permission_required" : "missing", issue: issueCode(error) }); return false; }
  }
  async grantFolderPermission(): Promise<boolean> {
    const r = this.resources; if (!r || !(r.pendingFolder ?? r.folder) || !this.resourceCurrent(r) || !this.grant()) return false;
    const epoch = this.epoch, folder = (r.pendingFolder ?? r.folder)!;
    try {
      const permission = await folder.handle.requestPermission({ mode: "readwrite" });
      if (!this.resourceCurrent(r) || epoch !== this.epoch || (r.pendingFolder ?? r.folder) !== folder || !this.grant()) return false;
      if (permission === "granted" && folder !== r.folder) {
        await r.photos.rememberFolder(folder);
        if (!this.resourceCurrent(r) || epoch !== this.epoch || r.pendingFolder !== folder || !this.grant()) return false;
        r.folder = folder; r.pendingFolder = null;
      }
      this.publish({ folder: permission === "granted" ? "ready" : "permission_required", issue: permission === "granted" ? null : "permission_required" }); this.updateResources(r);
      if (permission === "granted") this.wakeEvidence(r);
      return permission === "granted";
    } catch { if (this.resourceCurrent(r) && epoch === this.epoch) this.publish({ issue: "permission_required", folder: "permission_required" }); return false; }
  }
  async prepareCamera(): Promise<boolean> {
    const r = this.resources;
    // Starting a camera before the study START reply puts it on the old authority epoch.
    if (!r || !this.resourceCurrent(r) || !this.binding() || this.waitingForEndStop || this.renewalAttempt) return false;
    const epoch = this.epoch;
    return this.openCamera(r, () => this.resourceCurrent(r) && epoch === this.epoch && !!this.grant());
  }
  private async openCamera(r: Resources, current: () => boolean): Promise<boolean> {
    try {
      await r.camera.start(r.grantAbort.signal);
      if (!current()) {
        if (!this.resourceCurrent(r) || !this.grant()) r.camera.stop();
        return false;
      }
      this.updateResources(r); return r.camera.getState().status === "ready";
    } catch (error) { if (current()) { this.publish({ issue: issueCode(error) }); this.updateResources(r); } return false; }
  }
  /** Reconnect the fixed interval outbox independently of camera, model loading, stream or new START. */
  private async prepareIntervalRecovery(r: Resources): Promise<boolean> {
    if (!r.interval) return true;
    const epoch = this.epoch;
    await r.interval.tick();
    if (!this.resourceCurrent(r) || epoch !== this.epoch || !this.grant()) return false;
    const ready = await r.interval.prepare(r.analysis.getSnapshot().behavior.model);
    if (!this.resourceCurrent(r) || epoch !== this.epoch || !this.grant()) return false;
    this.updateResources(r); return ready;
  }
  private async prepareProtocol(r: Resources): Promise<boolean> {
    if (!this.resourceCurrent(r) || !this.binding()) return false;
    const epoch = this.epoch, ready = await (r.protocol.getSnapshot().pendingStage ? r.protocol.retry() : r.protocol.prepare());
    if (!this.resourceCurrent(r) || epoch !== this.epoch || !this.grant()) return false;
    if (ready && r.planPolicy) {
      const policyReady = await (r.planPolicy.getSnapshot().pending ? r.planPolicy.retry() : r.planPolicy.prepare());
      if (!this.resourceCurrent(r) || epoch !== this.epoch || !this.grant()) return false;
      if (!policyReady || !this.usablePolicy(r, r.protocol.activeBinding())) { this.updateResources(r); return false; }
    }
    if (ready) await r.analysis.prepare();
    if (!this.resourceCurrent(r) || epoch !== this.epoch || !this.grant()) return false;
    if (ready && r.interval && !await r.interval.prepare(r.analysis.getSnapshot().behavior.model)) { this.updateResources(r); return false; }
    if (!this.resourceCurrent(r) || epoch !== this.epoch || !this.grant()) return false;
    this.updateResources(r);
    return ready && (!(this.options.requirePlanPolicy || this.options.intervalSync) || !!this.usablePolicy(r, r.protocol.activeBinding()));
  }
  private cancelCaptureContinuation(): void {
    if (this.renewalAttempt?.phase === "closing_plan") this.renewalAttempt.resume = false;
    else this.renewalAttempt = null;
  }
  private async closeBeforeLeaseRenewal(signal: AbortSignal): Promise<void> {
    const r = this.resources;
    if (signal.aborted || !r || !this.resourceCurrent(r) || !this.binding() || this.renewalAttempt
      || r.producer.getSnapshot().phase !== "running") return;
    const renewal: CaptureRenewal = { phase: "closing_plan", resume: true, predecessor: null };
    this.renewalAttempt = renewal;
    // The STOP must be witnessed before the server closes this connection revision.
    // The server clock may be behind the estimate by the reading's uncertainty.
    const plan = r.activePlan;
    const stop = r.producer.stop("connection_renewed");
    if (plan && stop?.clockSyncId && r.interval) renewal.predecessor = { plan, stoppedAt: stop.capturedAt };
    const uncertainty = stop?.clockUncertaintyMs ?? null;
    r.analysis.stop();
    this.updateResources(r);
    if (uncertainty === null || signal.aborted) return;
    const waitMs = 2 * (Math.ceil(uncertainty) + 1);
    await new Promise<void>(resolve => {
      const finish = () => { this.runtime.timer.clear(timer); signal.removeEventListener("abort", finish); resolve(); };
      const timer = this.runtime.timer.set(finish, waitMs);
      signal.addEventListener("abort", finish, { once: true });
    });
  }
  private runAutomaticCapture(r: Resources): void {
    if (!this.options.automaticCapture || this.setup || this.automaticTask || this.startAttempt || this.renewalAttempt
      || this.waitingForEndStop || this.state.folder !== "ready" || !this.binding()
      || this.runtime.monotonicNow() < this.automaticRetryAt) return;
    const phase = r.producer.getSnapshot().phase;
    if (phase === "running" || phase === "acquiring") return;
    const epoch = this.epoch, stopGeneration = this.stopGeneration;
    const current = () => this.resourceCurrent(r) && epoch === this.epoch && stopGeneration === this.stopGeneration
      && !this.waitingForEndStop && !this.renewalAttempt && !!this.binding();
    this.automaticTask = Promise.resolve().then(async () => {
      if (this.state.issue === "permission_denied") {
        if (!await this.runtime.cameraPermissionGranted?.() || !current()) return;
        this.publish({ issue: null });
      }
      await r.producer.whenPlanSettled();
      await r.producer.whenWorkSettled?.();
      if (!current() || !await this.prepareProtocol(r) || !current()) return;
      if (!await this.openCamera(r, current) || !current()) return;
      await this.beginCapture(r);
    }).catch(error => {
      if (current()) this.publish({ issue: issueCode(error) });
    }).finally(() => {
      this.automaticTask = null;
      if (current()) this.automaticRetryAt = this.runtime.monotonicNow() + 5_000;
    });
  }
  private async continueCapture(r: Resources, renewal: CaptureRenewal): Promise<void> {
    const current = () => this.renewalAttempt === renewal && this.resourceCurrent(r) && !!this.binding();
    let started = false;
    try {
      await r.producer.whenPlanSettled();
      await r.producer.whenWorkSettled?.();
      if (!current() || r.producer.getSnapshot().phase === "error") return;
      if (!await this.prepareProtocol(r) || !current() || !r.folder || this.state.folder !== "ready") return;
      if (!await hasFolderWritePermission(r.folder)) {
        if (current()) this.publish({ folder: "permission_required", issue: "permission_required", canCapture: false });
        return;
      }
      if (!current() || !await this.openCamera(r, current) || !current()) return;
      started = await this.beginCapture(r, renewal.predecessor);
    } catch (error) {
      if (current()) this.publish({ issue: issueCode(error) });
    } finally {
      if (this.renewalAttempt === renewal) {
        this.renewalAttempt = null;
        if (!started) r.camera.stop();
        this.updateResources(r);
      }
    }
  }
  async start(): Promise<boolean> {
    if (this.waitingForEndStop || this.renewalAttempt || this.startAttempt) return false;
    const r = this.resources; if (!r || !this.resourceCurrent(r)) return false;
    this.synchronize(); this.updateResources(r);
    return !this.renewalAttempt && this.beginCapture(r);
  }
  private async beginCapture(r: Resources, predecessor?: CaptureRenewal["predecessor"]): Promise<boolean> {
    if (this.startAttempt || !this.state.canCapture || !r.folder || !this.resourceCurrent(r)) return false;
    const attempt = Symbol();
    this.startAttempt = attempt;
    try { return await this.startPrepared(r, r.folder, attempt, predecessor); }
    finally { if (this.startAttempt === attempt) this.startAttempt = null; }
  }
  private async startPrepared(r: Resources, folder: LocalFolderRecord, attempt: symbol, predecessor?: CaptureRenewal["predecessor"]): Promise<boolean> {
    const epoch = this.epoch;
    const ownsCapture = () => this.resourceCurrent(r) && epoch === this.epoch && r.folder === folder && !!this.grant();
    const currentAttempt = () => this.startAttempt === attempt && ownsCapture();
    const canWrite = await hasFolderWritePermission(folder);
    if (!currentAttempt()) return false;
    if (!canWrite) {
      r.producer.stop("permission_required");
      this.publish({ folder: "permission_required", issue: "permission_required", canCapture: false }); return false;
    }
    if (r.analysis.getSnapshot().behavior.phase !== "ready") await r.analysis.prepare();
    if (!currentAttempt()) return false;
    const binding = this.binding(), stream = r.protocol.activeBinding();
    if (!binding || !stream || !sameBinding(binding, stream) || r.camera.getState().status !== "ready") return false;
    const policy = this.usablePolicy(r, stream);
    if ((this.options.requirePlanPolicy || this.options.intervalSync) && !policy) return false;
    if (r.interval && !await r.interval.prepare(r.analysis.getSnapshot().behavior.model)) return false;
    if (!currentAttempt()) return false;
    const planId = this.nextId(), sampling = policy?.capture ?? r.settings.capture;
    const planIdentity: Omit<CapturePlanStart, "reading"> = {
      schemaVersion: 1, planId, accountId: r.owner.accountId, binding: structuredClone(binding),
      captureStreamId: stream.captureStreamId, bindingRevision: stream.bindingRevision,
      settingsVersion: policy?.settingsVersion ?? r.settings.policyVersion, policyReceiptId: policy?.policyReceiptId ?? null,
      policyHash: policy?.policyHash ?? null, samplingPolicyVersion: sampling.version,
      analysisScheduleVersion: sampling.analysisScheduleVersion, cadenceMs: sampling.cadenceMs,
    };
    const previous = predecessor?.plan;
    const compatiblePredecessor = predecessor && previous && previous.captureStreamId !== stream.captureStreamId
      && previous.policyHash !== null && previous.policyHash === planIdentity.policyHash
      && previous.settingsVersion === planIdentity.settingsVersion && previous.samplingPolicyVersion === planIdentity.samplingPolicyVersion
      && previous.analysisScheduleVersion === planIdentity.analysisScheduleVersion && previous.cadenceMs === planIdentity.cadenceMs
      && sameBinding(previous.binding, binding);
    let planStart: CapturePlanStart | null = null;
    const started = await r.producer.start({ binding, captureStreamId: stream.captureStreamId, slotIdPrefix: planId,
      policy: sampling, folderId: folder.folderId, storagePolicy: r.settings.storage }, {
      current: () => {
        if (!ownsCapture() || !sameBinding(planIdentity.binding, this.binding())) return false;
        const active = r.protocol.activeBinding();
        return active?.captureStreamId === planIdentity.captureStreamId && active.bindingRevision === planIdentity.bindingRevision
          && (!r.planPolicy || this.usablePolicy(r, active)?.policyReceiptId === planIdentity.policyReceiptId);
      },
      readTime: () => r.time.read(),
      recordStart: async reading => {
        let renewal: StudyIntervalRenewal | undefined;
        if (compatiblePredecessor && reading.clockSyncId && predecessor.stoppedAt <= reading.capturedAt
          && Date.parse(reading.capturedAt) - Date.parse(predecessor.stoppedAt) <= sampling.cadenceMs) {
          renewal = { previousCaptureStreamId: previous.captureStreamId, previousPlanId: previous.planId, previousPlanStoppedAt: predecessor.stoppedAt };
        }
        planStart = { ...planIdentity, reading, ...(renewal ? { renewal } : {}) };
        await r.plans.start(planStart);
        await r.interval?.recordStart(planStart, sampling.targetScope);
        if (ownsCapture()) r.activePlan = planStart;
        r.planDirty = true; void this.reconcilePlans(r);
      },
      beforeFirstFrame: async () => {
        // Folder permission can change while the START transaction is committing.
        const permitted = await hasFolderWritePermission(folder);
        if (!currentAttempt()) return "session_changed";
        if (permitted) return null;
        this.publish({ folder: "permission_required", issue: "permission_required", canCapture: false });
        return "permission_required";
      },
      recordStop: async (reading, reason, captureEnabled) => {
        if (!planStart) throw new Error("plan_start_missing");
        r.lastStop = { start: planStart, reading, receipt: null };
        await r.plans.stop(planStart, { reading, reason, captureEnabled });
        await r.interval?.recordStop(planStart, { reading, reason, captureEnabled });
        if (r.activePlan === planStart) r.activePlan = null;
        r.planDirty = true; void this.reconcilePlans(r);
      },
    });
    if (!currentAttempt()) return false;
    this.updateResources(r); return started;
  }
  stop(): void {
    this.stopGeneration++;
    this.cancelCaptureContinuation();
    this.startAttempt = null;
    const r = this.resources; if (!r) return;
    r.producer.stop("user_stopped"); r.analysis.stop(); r.camera.stop(); this.updateResources(r);
    void r.producer.whenPlanSettled().then(() => r.producer.whenWorkSettled?.()).then(async () => {
      await r.interval?.seal(true);
      if (this.resourceCurrent(r) && this.grant()) await r.interval?.flush();
    }).catch(error => { if (this.resourceCurrent(r)) this.publish({ issue: issueCode(error) }); });
  }
  stopBeforeSessionEnd(): Promise<ResumeCaptureAfterRejectedEnd | null> {
    if (this.endStopTask) return this.endStopTask;
    const task = Promise.resolve().then(() => this.finishCaptureBeforeEnd()).finally(() => {
      if (this.endStopTask === task) this.endStopTask = null;
    });
    this.endStopTask = task;
    return task;
  }
  private async finishCaptureBeforeEnd(): Promise<ResumeCaptureAfterRejectedEnd | null> {
    const r = this.resources, binding = this.binding();
    if (!r || !binding) return null;
    const folder = r.folder;
    const phase = r.producer.getSnapshot().phase;
    const wasCapturing = phase === "running" || phase === "acquiring" || this.renewalAttempt?.resume === true;
    this.waitingForEndStop = true;
    this.stop();
    const stopGeneration = this.stopGeneration;
    try {
      const scope = this.captureDeliveryScope();
      if ((this.options.deliverPlanEvents || this.options.intervalSync) && scope?.currentGrant() && !browserOffline()) {
        await this.waitForEndStop(r, binding, scope.signal);
      }
    } finally {
      this.waitingForEndStop = false;
      if (this.resources) this.updateResources(this.resources);
    }
    return wasCapturing && !this.options.automaticCapture ? async () => {
      const stillOriginal = () => this.stopGeneration === stopGeneration && this.resourceCurrent(r)
        && r.folder === folder && sameBinding(binding, this.binding()) && this.connectionAvailable() && !browserOffline();
      if (!stillOriginal()) return false;
      if (!r.protocol.activeBinding() && !await this.prepare()) return false;
      if (!stillOriginal() || !await this.prepareCamera()) return false;
      if (!stillOriginal()) return false;
      return this.start();
    } : null;
  }
  private async waitForEndStop(r: Resources, binding: CaptureSessionBinding, grantSignal: AbortSignal): Promise<void> {
    const cancellation = new AbortController(), signal = AbortSignal.any([grantSignal, cancellation.signal]);
    if (signal.aborted) return;
    const timer = this.runtime.timer.set(() => cancellation.abort(), endStopWaitMs);
    let cleanup = () => {};
    let finish: () => void = () => {};
    const limit = new Promise<void>(resolve => { finish = resolve; });
    signal.addEventListener("abort", finish, { once: true });
    try {
      await Promise.race([(async () => {
        await r.producer.whenPlanSettled();
        if (signal.aborted) return;
        const stop = r.lastStop;
        if (!stop || !sameBinding(binding, stop.start.binding) || !stop.reading?.clockSyncId || stop.receipt) return;
        const acknowledged = new Promise<void>(resolve => {
          stop.notify = resolve;
          cleanup = () => { delete stop.notify; resolve(); };
        });
        void this.reconcilePlans(r).then(async () => {
          // An older drain may have snapshotted the journal before this exact STOP was written.
          if (r.planDirty && !signal.aborted) await this.reconcilePlans(r);
          if (signal.aborted) return;
          // A committed ACK can outlive the dispatch grant that wrote it.
          const rows = await r.delivery.list(r.owner);
          if (signal.aborted) return;
          const persisted = rows.find(row => row.kind === "plan" && row.state === "acknowledged" && "planId" in row.body
            && row.body.kind === "stop" && row.body.planId === stop.start.planId);
          const checked = persisted ? validateCapturePlanEventResult(persisted.receipt) : null;
          if (checked?.ok && (checked.value.status === "accepted" || checked.value.status === "duplicate")) {
            acknowledgeStop(stop, checked.value.receipt);
          }
          if (!stop.receipt) await r.dispatcher.flush();
        }).catch(() => cancellation.abort());
        await acknowledged;
      })(), limit]);
    } catch { /* Keep the journal available for normal recovery when the server cannot confirm STOP. */ }
    finally {
      cleanup();
      cancellation.abort();
      signal.removeEventListener("abort", finish);
      this.runtime.timer.clear(timer);
    }
  }
  async flush(): Promise<void> { const r = this.resources; if (r && this.resourceCurrent(r) && this.grant()) { await this.reconcilePlans(r); await r.dispatcher.flush(); await r.interval?.flush(); void r.interval?.retryPhotos().catch(()=>{}); if (this.resourceCurrent(r)) this.updateResources(r); } }
  destroy(): void {
    if (this.disposed) return;
    this.renewalAttempt = null; this.invalidateSetup(); this.owner = null; this.epoch++; this.clearResources();
    for (const remove of this.unsubscribe) remove();
    this.publish({ phase: "destroyed", visible: false, planPolicy: null, canCapture: false, renewingCapture: false, camera: "idle", folder: "missing" });
    this.disposed = true; this.listeners.clear();
  }
}
