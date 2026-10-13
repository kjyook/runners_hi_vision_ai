export const VISION_SCHEMA_VERSION = "1.0.0" as const;
export const VISION_AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"] as const;
export const VISION_ADAPTER_IDS = ["lightweight", "small-vlm", "gemma"] as const;
export const VISION_RUN_STATUSES = ["ok", "unsupported", "input_error", "download_error", "load_error", "timeout", "invalid_output", "device_lost", "cancelled", "runtime_error"] as const;
export type VisionAxis = typeof VISION_AXES[number];
export type VisionAdapterId = typeof VISION_ADAPTER_IDS[number];
export type VisionRunStatus = typeof VISION_RUN_STATUSES[number];
export type ObservationValue = "yes" | "no" | "unknown";
export type VisionPhase = "preparation" | "warmup" | "evaluation";
export type VisionObservations = Readonly<Record<VisionAxis, ObservationValue>>;
export type VisionReasonCodes = Readonly<Record<VisionAxis, string | null>>;
export type VisionEvidence = Readonly<Record<VisionAxis, string | null>>;
export type VisionCapabilities = Readonly<Record<VisionAxis, boolean>>;

export const CANONICAL_VISION_PROMPT = `Report visible evidence from this single photo.
person_visible means a person is visible.
head_down means the person's head is bowed down.
phone_interaction means the person holds or interacts with a phone.
reading_or_writing means visible reading of a book or document, or writing.
Use only "yes", "no", or "unknown". Use unknown for unclear, hidden, or out-of-frame evidence. Use no only when the opposite is visibly supported.
Do not infer concentration, understanding, sleep, or why a phone is used.
Return only one JSON object. Replace each example value with the observation from the photo:
{"person_visible":"unknown","head_down":"unknown","phone_interaction":"unknown","reading_or_writing":"unknown"}`;

export interface VisionProfile {
  readonly version: string;
  readonly prompt: string;
  readonly promptHash: string;
  readonly maxNewTokens: number;
  readonly doSample: false;
  readonly enableThinking: false;
  readonly outputConstraint: "json-token-trie-v1";
  readonly inferenceTimeoutMs: number;
}

// Hash covers the UTF-8 prompt above, without a trailing newline.
export const VISION_PROFILE: VisionProfile = Object.freeze({
  version: "web-vision-v4",
  prompt: CANONICAL_VISION_PROMPT,
  promptHash: "95b93454015301a2c7c266f22bf51a8aa4e3fbbd20314840a34d283579ddf335",
  maxNewTokens: 192,
  doSample: false,
  enableThinking: false,
  outputConstraint: "json-token-trie-v1",
  inferenceTimeoutMs: 120_000,
});

export interface VisionMetric {
  readonly value: number | null;
  readonly status: "observed" | "estimated" | "unavailable";
  readonly reason: string | null;
}
export function observed(value: number): VisionMetric {
  if (!Number.isFinite(value) || value < 0) throw new RangeError("Measurement must be finite and nonnegative");
  return { value, status: "observed", reason: null };
}
export function estimated(value: number, reason: string): VisionMetric {
  if (!Number.isFinite(value) || value < 0) throw new RangeError("Estimate must be finite and nonnegative");
  return { value, status: "estimated", reason };
}
export function unavailable(reason: string): VisionMetric {
  return { value: null, status: "unavailable", reason };
}

export interface VisionRuntime {
  readonly name: string;
  readonly version: string;
  readonly device: "webgpu" | "wasm" | "cpu" | "fixture";
  readonly dtype: string;
}
export interface VisionDeviceProfile {
  readonly browser: string;
  readonly platform: string;
  readonly hardwareConcurrency: number | null;
  readonly deviceMemoryGB: VisionMetric;
  readonly webgpu: {
    readonly status: "available" | "unavailable" | "probe_error";
    readonly features: readonly string[];
    readonly limits: Readonly<Record<string, number>>;
  };
}
export type VisionCacheState = "not_checked" | "empty" | "partial" | "present" | "evicted" | "deleted" | "unavailable" | "mixed";
export interface VisionAssetMetrics {
  readonly fileBytesEstimate: VisionMetric;
  readonly downloadBytes: VisionMetric;
  readonly cacheState: VisionCacheState;
  readonly requestedFiles: readonly { readonly id: string; readonly bytes: VisionMetric; readonly source: "cache" | "network" | "unknown" }[];
}
export interface VisionMemoryMetrics {
  readonly javascriptHeapBytes: VisionMetric;
  readonly gpuBytes: VisionMetric;
}
export interface VisionTimings {
  readonly prepareMs: VisionMetric;
  readonly preprocessMs: VisionMetric;
  readonly inferenceMs: VisionMetric;
  readonly postprocessMs: VisionMetric;
  readonly endToEndMs: VisionMetric;
}
export interface VisionRunResult {
  readonly schemaVersion: typeof VISION_SCHEMA_VERSION;
  readonly profileVersion: string;
  readonly promptHash: string;
  readonly runId: string;
  readonly sampleId: string;
  readonly repetitionIndex: number;
  readonly phase: VisionPhase;
  readonly startedAt: string;
  readonly source: "actual" | "fixture";
  readonly adapterId: VisionAdapterId;
  readonly modelRevision: string;
  readonly runtime: VisionRuntime;
  readonly deviceProfile: VisionDeviceProfile;
  readonly runStatus: VisionRunStatus;
  readonly observations: VisionObservations | null;
  readonly reasonCode: string | null;
  readonly reasonCodes: VisionReasonCodes;
  readonly evidence: VisionEvidence;
  readonly capabilities: VisionCapabilities;
  readonly inputPolicy: string;
  readonly timings: VisionTimings;
  readonly assetMetrics: VisionAssetMetrics;
  readonly memoryMetrics: VisionMemoryMetrics;
}

export function axisRecord<T>(value: T): Record<VisionAxis, T> {
  return { person_visible: value, head_down: value, phone_interaction: value, reading_or_writing: value };
}

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
function exactKeys(value: Record<string, unknown>, keys: readonly string[]): boolean {
  return Object.keys(value).length === keys.length && keys.every((key) => Object.hasOwn(value, key));
}
function member<T extends string>(value: unknown, values: readonly T[]): value is T {
  return typeof value === "string" && values.includes(value as T);
}
function axisValues(value: unknown, check: (item: unknown) => boolean): boolean {
  return record(value) && exactKeys(value, VISION_AXES) && VISION_AXES.every((axis) => check(value[axis]));
}
const nullableString = (value: unknown): boolean => value === null || typeof value === "string";
const finiteNonnegative = (value: unknown): value is number => typeof value === "number" && Number.isFinite(value) && value >= 0;
export function isVisionMetric(value: unknown): value is VisionMetric {
  if (!record(value) || !exactKeys(value, ["value", "status", "reason"])) return false;
  if (value.status === "unavailable") return value.value === null && typeof value.reason === "string" && value.reason.length > 0;
  if (value.status === "observed") return finiteNonnegative(value.value) && value.reason === null;
  return value.status === "estimated" && finiteNonnegative(value.value) && typeof value.reason === "string" && value.reason.length > 0;
}
export function isVisionObservations(value: unknown): value is VisionObservations {
  return axisValues(value, (item) => member(item, ["yes", "no", "unknown"]));
}

/** Deliberately rejects prose, fences, extra keys, and missing axes. */
export function parseVisionObservations(text: string): VisionObservations | null {
  try {
    const parsed: unknown = JSON.parse(text.trim());
    const keys = [...text.matchAll(/"(person_visible|head_down|phone_interaction|reading_or_writing)"\s*:/g)].map((match) => match[1]);
    if (keys.length !== VISION_AXES.length || new Set(keys).size !== VISION_AXES.length) return null;
    return isVisionObservations(parsed) ? parsed : null;
  } catch { return null; }
}

export function isVisionDeviceProfile(value: unknown): value is VisionDeviceProfile {
  if (!record(value) || !exactKeys(value, ["browser", "platform", "hardwareConcurrency", "deviceMemoryGB", "webgpu"])) return false;
  const gpu = value.webgpu;
  return typeof value.browser === "string" && typeof value.platform === "string"
    && (value.hardwareConcurrency === null || (finiteNonnegative(value.hardwareConcurrency) && Number.isInteger(value.hardwareConcurrency)))
    && isVisionMetric(value.deviceMemoryGB) && record(gpu) && exactKeys(gpu, ["status", "features", "limits"])
    && member(gpu.status, ["available", "unavailable", "probe_error"])
    && Array.isArray(gpu.features) && gpu.features.every((item) => typeof item === "string")
    && record(gpu.limits) && Object.values(gpu.limits).every(finiteNonnegative);
}

export function isVisionRunResult(value: unknown): value is VisionRunResult {
  if (!record(value) || !exactKeys(value, ["schemaVersion", "profileVersion", "promptHash", "runId", "sampleId", "repetitionIndex", "phase", "startedAt", "source", "adapterId", "modelRevision", "runtime", "deviceProfile", "runStatus", "observations", "reasonCode", "reasonCodes", "evidence", "capabilities", "inputPolicy", "timings", "assetMetrics", "memoryMetrics"])) return false;
  if (value.schemaVersion !== VISION_SCHEMA_VERSION || typeof value.profileVersion !== "string" || typeof value.promptHash !== "string"
    || !/^[a-f0-9]{64}$/.test(value.promptHash) || typeof value.runId !== "string" || typeof value.sampleId !== "string"
    || !/^run-[a-zA-Z0-9-]+$/.test(value.runId) || !/^sample-[a-zA-Z0-9-]+$/.test(value.sampleId)
    || !finiteNonnegative(value.repetitionIndex) || !Number.isInteger(value.repetitionIndex) || value.repetitionIndex < 1
    || !member(value.phase, ["preparation", "warmup", "evaluation"]) || typeof value.startedAt !== "string" || !/^\d{4}-\d{2}-\d{2}T/.test(value.startedAt) || !Number.isFinite(Date.parse(value.startedAt))
    || !member(value.source, ["actual", "fixture"]) || !member(value.adapterId, VISION_ADAPTER_IDS) || typeof value.modelRevision !== "string"
    || !isVisionDeviceProfile(value.deviceProfile) || !member(value.runStatus, VISION_RUN_STATUSES) || !nullableString(value.reasonCode)
    || !axisValues(value.reasonCodes, nullableString) || !axisValues(value.evidence, nullableString) || !axisValues(value.capabilities, (item) => typeof item === "boolean") || typeof value.inputPolicy !== "string") return false;
  const runtime = value.runtime;
  if (!record(runtime) || !exactKeys(runtime, ["name", "version", "device", "dtype"]) || typeof runtime.name !== "string" || typeof runtime.version !== "string" || typeof runtime.dtype !== "string" || !member(runtime.device, ["webgpu", "wasm", "cpu", "fixture"])) return false;
  const timings = value.timings;
  if (!record(timings) || !exactKeys(timings, ["prepareMs", "preprocessMs", "inferenceMs", "postprocessMs", "endToEndMs"]) || !Object.values(timings).every(isVisionMetric)) return false;
  const memory = value.memoryMetrics;
  if (!record(memory) || !exactKeys(memory, ["javascriptHeapBytes", "gpuBytes"]) || !Object.values(memory).every(isVisionMetric)) return false;
  const assets = value.assetMetrics;
  if (!record(assets) || !exactKeys(assets, ["fileBytesEstimate", "downloadBytes", "cacheState", "requestedFiles"]) || !isVisionMetric(assets.fileBytesEstimate) || !isVisionMetric(assets.downloadBytes)
    || !member(assets.cacheState, ["not_checked", "empty", "partial", "present", "evicted", "deleted", "unavailable", "mixed"]) || !Array.isArray(assets.requestedFiles)
    || !assets.requestedFiles.every((file) => record(file) && exactKeys(file, ["id", "bytes", "source"]) && typeof file.id === "string" && isVisionMetric(file.bytes) && member(file.source, ["cache", "network", "unknown"]))) return false;
  if (value.runStatus !== "ok") return value.observations === null && typeof value.reasonCode === "string" && value.reasonCode.length > 0 && VISION_AXES.every((axis) => (value.evidence as VisionEvidence)[axis] === null);
  if (!isVisionObservations(value.observations) || value.reasonCode !== null) return false;
  return VISION_AXES.every((axis) => (value.capabilities as VisionCapabilities)[axis] || ((value.observations as VisionObservations)[axis] === "unknown" && (value.reasonCodes as VisionReasonCodes)[axis] === "unsupported_observation"));
}

/** Reconstruct known fields only; caller cannot leak File, raw text, or filenames. */
export function exportVisionRun(result: VisionRunResult): VisionRunResult {
  const exported: VisionRunResult = {
    schemaVersion: result.schemaVersion, profileVersion: result.profileVersion, promptHash: result.promptHash,
    runId: result.runId, sampleId: result.sampleId, repetitionIndex: result.repetitionIndex, phase: result.phase,
    startedAt: result.startedAt, source: result.source, adapterId: result.adapterId, modelRevision: result.modelRevision,
    runtime: result.runtime, deviceProfile: result.deviceProfile, runStatus: result.runStatus,
    observations: result.observations, reasonCode: result.reasonCode, reasonCodes: result.reasonCodes,
    evidence: result.evidence, capabilities: result.capabilities, inputPolicy: result.inputPolicy,
    timings: result.timings, assetMetrics: result.assetMetrics, memoryMetrics: result.memoryMetrics,
  };
  if (!isVisionRunResult(exported)) throw new TypeError("Invalid vision run cannot be exported");
  return exported;
}
