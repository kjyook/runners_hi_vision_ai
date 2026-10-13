import { VISION_PROFILE, VISION_RUN_STATUSES, VISION_SCHEMA_VERSION, axisRecord, estimated, isVisionRunResult, observed, unavailable, type VisionAdapterId, type VisionDeviceProfile, type VisionPhase, type VisionProfile, type VisionRunResult, type VisionRunStatus } from "@runners-high/contracts";
import type { AdapterAnalysis, AdapterPreparation, AdapterProgress } from "./adapter";
import type { FixtureId } from "./fixtures";
import type { VisionWorkerCommand, VisionWorkerResponse } from "./protocol";

export type ControllerState = "idle" | "preparing" | "ready" | "running" | "error" | "disposed";
export interface WorkerPort {
  postMessage(message: VisionWorkerCommand & { fixtureId?: FixtureId }): void;
  terminate(): void;
  onmessage: ((event: MessageEvent<VisionWorkerResponse>) => void) | null;
  onerror: ((event: ErrorEvent) => void) | null;
}
export interface ControllerSnapshot {
  readonly state: ControllerState;
  readonly adapterId: VisionAdapterId | null;
  readonly visible: boolean;
  readonly progress: AdapterProgress | null;
  readonly failure: { status: VisionRunStatus; reasonCode: string } | null;
  readonly preparation: AdapterPreparation | null;
  readonly prepareMs: number | null;
}
export interface PrepareOptions {
  readonly deviceProfile: VisionDeviceProfile;
  readonly assetBaseUrl?: string;
  readonly useBrowserCache?: boolean;
  readonly fixtureId?: FixtureId;
}
export class ControllerFailure extends Error {
  constructor(readonly status: Exclude<VisionRunStatus, "ok">, readonly reasonCode: string) { super(reasonCode); }
}

export interface VisionSelectionSnapshot {
  readonly candidateId: VisionAdapterId;
  readonly transitioning: boolean;
  readonly generation: number;
}

/** Shared by the actual UI and regression tests; state changes precede await. */
export class VisionUiSelection {
  private snapshot: VisionSelectionSnapshot;
  private listeners = new Set<(snapshot: VisionSelectionSnapshot) => void>();
  constructor(candidateId: VisionAdapterId = "lightweight") { this.snapshot = { candidateId, transitioning: false, generation: 0 }; }
  getSnapshot(): VisionSelectionSnapshot { return this.snapshot; }
  subscribe(listener: (snapshot: VisionSelectionSnapshot) => void): () => void { this.listeners.add(listener); listener(this.snapshot); return () => this.listeners.delete(listener); }
  private update(snapshot: VisionSelectionSnapshot): void { this.snapshot = snapshot; for (const listener of this.listeners) listener(snapshot); }
  async transition(candidateId: VisionAdapterId, release: () => Promise<void>): Promise<boolean> {
    const generation = this.snapshot.generation + 1;
    this.update({ candidateId, transitioning: true, generation });
    try { await release(); }
    finally { if (generation === this.snapshot.generation) this.update({ candidateId, transitioning: false, generation }); }
    return generation === this.snapshot.generation;
  }
  getPrepareAdapterId(): VisionAdapterId {
    if (this.snapshot.transitioning) throw new ControllerFailure("cancelled", "model_selection_transitioning");
    return this.snapshot.candidateId;
  }
  getReadyBinding(controller: ControllerSnapshot): { adapterId: VisionAdapterId; source: "actual" | "fixture" } {
    const candidateId = this.getPrepareAdapterId();
    if (controller.state !== "ready" || !controller.adapterId || !controller.preparation) throw new ControllerFailure("runtime_error", "adapter_not_ready");
    if (controller.adapterId !== candidateId) throw new ControllerFailure("runtime_error", "selected_model_not_prepared");
    return { adapterId: controller.adapterId, source: controller.preparation.runtime.device === "fixture" ? "fixture" : "actual" };
  }
}
const safeReason = (reason: string): string => /^[a-z0-9_.-]{1,100}$/.test(reason) ? reason : "adapter_error";
function failureStatus(value: string): Exclude<VisionRunStatus, "ok"> {
  return VISION_RUN_STATUSES.includes(value as VisionRunStatus) && value !== "ok" ? value as Exclude<VisionRunStatus, "ok"> : "runtime_error";
}
const randomId = (): string => globalThis.crypto?.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(16).slice(2)}`;

/** Sole owner of a worker; cancellation terminates it and invalidates its epoch. */
export class VisionController {
  private worker: WorkerPort | null = null;
  private pending = new Map<string, { resolve: (response: VisionWorkerResponse) => void; reject: (error: ControllerFailure) => void; timer: ReturnType<typeof setTimeout> | null }>();
  private epoch = 0;
  private listeners = new Set<(snapshot: ControllerSnapshot) => void>();
  private visibleResolvers = new Set<() => void>();
  private profile: VisionProfile;
  private deviceProfile: VisionDeviceProfile | null = null;
  private source: "actual" | "fixture" = "actual";
  private snapshot: ControllerSnapshot = { state: "idle", adapterId: null, visible: true, progress: null, failure: null, preparation: null, prepareMs: null };
  constructor(private readonly makeWorker: () => WorkerPort, profile: VisionProfile = VISION_PROFILE, private readonly now: () => number = () => performance.now()) { this.profile = profile; }
  getSnapshot(): ControllerSnapshot { return this.snapshot; }
  subscribe(listener: (snapshot: ControllerSnapshot) => void): () => void { this.listeners.add(listener); listener(this.snapshot); return () => this.listeners.delete(listener); }
  private update(patch: Partial<ControllerSnapshot>): void { this.snapshot = { ...this.snapshot, ...patch }; for (const listener of this.listeners) listener(this.snapshot); }

  setVisible(visible: boolean): void {
    this.update({ visible });
    if (visible) { for (const resolve of this.visibleResolvers) resolve(); this.visibleResolvers.clear(); }
  }
  async waitUntilVisible(): Promise<void> {
    if (this.snapshot.visible) return;
    const epoch = this.epoch;
    await new Promise<void>((resolve) => this.visibleResolvers.add(resolve));
    if (epoch !== this.epoch) throw new ControllerFailure("cancelled", "cancelled_while_hidden");
  }

  private stopWorker(status: Exclude<VisionRunStatus, "ok"> = "cancelled", reasonCode = "worker_terminated"): void {
    ++this.epoch;
    if (this.worker) { this.worker.onmessage = null; this.worker.onerror = null; this.worker.terminate(); this.worker = null; }
    for (const pending of this.pending.values()) { if (pending.timer) clearTimeout(pending.timer); pending.reject(new ControllerFailure(status, reasonCode)); }
    this.pending.clear();
    for (const resolve of this.visibleResolvers) resolve();
    this.visibleResolvers.clear();
  }

  private request(command: VisionWorkerCommand & { fixtureId?: FixtureId }, timeoutMs?: number): Promise<VisionWorkerResponse> {
    const worker = this.worker;
    const epoch = this.epoch;
    if (!worker) return Promise.reject(new ControllerFailure("runtime_error", "worker_unavailable"));
    return new Promise((resolve, reject) => {
      const timer = timeoutMs === undefined ? null : setTimeout(() => {
        if (worker !== this.worker || epoch !== this.epoch) return;
        const reasonCode = command.type === "dispose" ? "dispose_timeout_worker_terminated" : "inference_timeout_worker_terminated";
        this.stopWorker("timeout", reasonCode);
        if (command.type === "dispose") this.update({ state: "disposed", preparation: null, progress: null, failure: { status: "timeout", reasonCode } });
      }, timeoutMs);
      this.pending.set(command.requestId, { resolve, reject, timer });
      try { worker.postMessage(command); } catch { this.stopWorker("runtime_error", "worker_post_failed"); this.update({ state: "error", preparation: null, failure: { status: "runtime_error", reasonCode: "worker_post_failed" } }); }
    });
  }
  private attachWorker(): void {
    const worker = this.makeWorker();
    this.worker = worker;
    worker.onmessage = (event) => {
      const response = event.data;
      const pending = this.pending.get(response.requestId);
      if (!pending || worker !== this.worker) return;
      if (response.type === "progress") { this.update({ progress: response.progress }); return; }
      this.pending.delete(response.requestId);
      if (pending.timer) clearTimeout(pending.timer);
      if (response.type === "error") pending.reject(new ControllerFailure(failureStatus(response.status), safeReason(response.reasonCode)));
      else pending.resolve(response);
    };
    worker.onerror = () => { if (worker !== this.worker) return; this.stopWorker("runtime_error", "worker_error"); this.update({ state: "error", preparation: null, failure: { status: "runtime_error", reasonCode: "worker_error" } }); };
  }

  async prepare(adapterId: VisionAdapterId, options: PrepareOptions): Promise<AdapterPreparation> {
    this.stopWorker();
    const epoch = this.epoch;
    this.deviceProfile = options.deviceProfile;
    this.source = options.fixtureId === undefined ? "actual" : "fixture";
    this.update({ state: "preparing", adapterId, progress: null, failure: null, preparation: null, prepareMs: null });
    const start = this.now();
    try {
      this.attachWorker();
      const response = await this.request({ type: "prepare", requestId: randomId(), adapterId, profile: this.profile, deviceProfile: options.deviceProfile, assetBaseUrl: options.assetBaseUrl, useBrowserCache: options.useBrowserCache ?? true, fixture: options.fixtureId !== undefined, fixtureId: options.fixtureId });
      if (response.type !== "prepared" || epoch !== this.epoch) throw new ControllerFailure("cancelled", "stale_preparation");
      const preparation = response.preparation;
      const probe: unknown = {
        schemaVersion: VISION_SCHEMA_VERSION, profileVersion: this.profile.version, promptHash: this.profile.promptHash,
        runId: "run-preparation-check", sampleId: "sample-preparation-check", repetitionIndex: 1, phase: "preparation", startedAt: new Date().toISOString(), source: this.source,
        adapterId, modelRevision: preparation.modelRevision, runtime: preparation.runtime, deviceProfile: options.deviceProfile,
        runStatus: "ok", observations: axisRecord("unknown"), reasonCode: null,
        reasonCodes: Object.fromEntries(Object.entries(preparation.capabilities).map(([axis, supported]) => [axis, supported ? "unclear_visual_evidence" : "unsupported_observation"])),
        evidence: axisRecord(null), capabilities: preparation.capabilities, inputPolicy: preparation.inputPolicy,
        timings: { prepareMs: observed(this.now() - start), preprocessMs: unavailable("preparation_check"), inferenceMs: unavailable("preparation_check"), postprocessMs: unavailable("preparation_check"), endToEndMs: unavailable("preparation_check") },
        assetMetrics: preparation.assetMetrics, memoryMetrics: preparation.memoryMetrics,
      };
      if (!isVisionRunResult(probe)) throw new ControllerFailure("load_error", "preparation_contract_invalid");
      this.update({ state: "ready", preparation: response.preparation, prepareMs: this.now() - start, failure: null });
      return response.preparation;
    } catch (error) {
      const failure = error instanceof ControllerFailure ? error : new ControllerFailure("load_error", "worker_creation_failed");
      if (epoch === this.epoch) { this.stopWorker(failure.status, failure.reasonCode); this.update({ state: "error", failure, preparation: null, prepareMs: this.now() - start }); }
      throw failure;
    }
  }

  async analyze(image: Blob, options: { sampleId: string; phase: VisionPhase; repetitionIndex: number }): Promise<VisionRunResult> {
    const preparation = this.snapshot.preparation;
    const adapterId = this.snapshot.adapterId;
    const deviceProfile = this.deviceProfile;
    if (this.snapshot.state !== "ready" || !preparation || !adapterId || !deviceProfile) throw new ControllerFailure("runtime_error", "adapter_not_ready");
    if (!this.snapshot.visible) throw new ControllerFailure("cancelled", "tab_hidden_new_run_paused");
    const epoch = this.epoch;
    const source = this.source;
    const startedAt = new Date().toISOString();
    const start = this.now();
    const prepareMs = this.snapshot.prepareMs;
    this.update({ state: "running", progress: { stage: "analyze", message: "이미지 관찰 실행 중" }, failure: null });
    let analysis: AdapterAnalysis;
    try {
      if (!image.size || !image.type.startsWith("image/")) throw new ControllerFailure("input_error", "invalid_image_blob");
      const response = await this.request({ type: "analyze", requestId: randomId(), image, context: { ...options, profile: this.profile } }, this.profile.inferenceTimeoutMs);
      if (response.type !== "analyzed") throw new ControllerFailure("runtime_error", "unexpected_worker_response");
      if (!response.analysis || typeof response.analysis !== "object" || !response.analysis.timings || typeof response.analysis.timings !== "object") throw new ControllerFailure("invalid_output", "analysis_contract_invalid");
      analysis = response.analysis;
    } catch (error) {
      const failure = error instanceof ControllerFailure ? error : new ControllerFailure("runtime_error", "analysis_failed");
      analysis = { runStatus: failure.status, observations: null, reasonCode: failure.reasonCode, reasonCodes: axisRecord(null), evidence: axisRecord(null), timings: { preprocessMs: unavailable("failed_run"), inferenceMs: unavailable("failed_run"), postprocessMs: unavailable("failed_run") } };
    }
    const timings = analysis.timings;
    let result: VisionRunResult = {
      schemaVersion: VISION_SCHEMA_VERSION, profileVersion: this.profile.version, promptHash: this.profile.promptHash,
      runId: `run-${randomId()}`, sampleId: options.sampleId, repetitionIndex: options.repetitionIndex, phase: options.phase, startedAt, source,
      adapterId, modelRevision: preparation.modelRevision, runtime: preparation.runtime, deviceProfile,
      runStatus: analysis.runStatus, observations: analysis.observations, reasonCode: analysis.reasonCode === null ? null : safeReason(analysis.reasonCode), reasonCodes: analysis.reasonCodes, evidence: analysis.evidence, capabilities: preparation.capabilities, inputPolicy: preparation.inputPolicy,
      timings: { prepareMs: prepareMs === null ? unavailable("not_measured") : observed(prepareMs), preprocessMs: timings.preprocessMs, inferenceMs: timings.inferenceMs, postprocessMs: timings.postprocessMs, endToEndMs: observed(this.now() - start) },
      assetMetrics: preparation.assetMetrics, memoryMetrics: preparation.memoryMetrics,
    };
    const checkedResult: unknown = result;
    if (!isVisionRunResult(checkedResult)) {
      result = { ...result, runStatus: "invalid_output", observations: null, reasonCode: "result_contract_invalid", reasonCodes: axisRecord(null), evidence: axisRecord(null), timings: { ...result.timings, preprocessMs: unavailable("invalid_output"), inferenceMs: unavailable("invalid_output"), postprocessMs: unavailable("invalid_output") } };
    }
    if (epoch === this.epoch) {
      const vlmRuntimeFailure = result.runStatus === "runtime_error" && (adapterId === "small-vlm" || adapterId === "gemma");
      if (result.runStatus === "device_lost" || vlmRuntimeFailure) {
        const status = result.runStatus as "device_lost" | "runtime_error";
        this.stopWorker(status, `${status}_worker_terminated`);
        this.update({ state: "error", preparation: null, progress: null, failure: { status, reasonCode: result.reasonCode ?? status } });
      }
      else this.update({ state: "ready", progress: result.runStatus === "invalid_output" && this.snapshot.progress?.message.startsWith("출력 형식 진단 (로컬):") ? this.snapshot.progress : null });
    } else if (!this.worker && this.getSnapshot().state === "running") this.update({ state: "error", preparation: null, failure: { status: result.runStatus, reasonCode: result.reasonCode ?? "worker_terminated" } });
    return result;
  }

  cancel(): void { this.stopWorker("cancelled", "user_cancelled_worker_terminated"); this.update({ state: "idle", progress: null, preparation: null, failure: { status: "cancelled", reasonCode: "user_cancelled_worker_terminated" } }); }
  async dispose(): Promise<void> {
    const worker = this.worker;
    const epoch = this.epoch;
    if (worker && !this.pending.size) {
      try { await this.request({ type: "dispose", requestId: randomId() }, 2_000); } catch { /* Termination below is the release boundary. */ }
    }
    // A new prepare/cancel may have replaced this lifecycle during await.
    // Its Worker and state belong to the new epoch, not this continuation.
    if (epoch !== this.epoch || worker !== this.worker) return;
    this.stopWorker();
    this.update({ state: "disposed", preparation: null, progress: null });
  }
}

export function unpreparedAssets(estimatedBytes: number) {
  return { fileBytesEstimate: estimated(estimatedBytes, "public_file_sum_reference"), downloadBytes: unavailable("not_prepared"), cacheState: "not_checked" as const, requestedFiles: [] };
}
