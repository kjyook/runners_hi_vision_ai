import type { VisionAdapterId, VisionAssetMetrics, VisionCapabilities, VisionDeviceProfile, VisionEvidence, VisionMemoryMetrics, VisionObservations, VisionPhase, VisionProfile, VisionReasonCodes, VisionRunStatus, VisionRuntime, VisionMetric } from "@runners-high/contracts";

export interface AdapterProgress {
  readonly stage: "download" | "load" | "warmup" | "analyze";
  readonly message: string;
  readonly loadedBytes?: number;
  readonly totalBytes?: number;
}
export interface PrepareContext {
  readonly profile: VisionProfile;
  readonly deviceProfile: VisionDeviceProfile;
  readonly assetBaseUrl?: string;
  readonly useBrowserCache: boolean;
  readonly onProgress: (progress: AdapterProgress) => void;
}
export interface AdapterPreparation {
  readonly modelRevision: string;
  readonly runtime: VisionRuntime;
  readonly capabilities: VisionCapabilities;
  readonly assetMetrics: VisionAssetMetrics;
  readonly memoryMetrics: VisionMemoryMetrics;
  readonly inputPolicy: string;
}
export interface AnalyzeContext {
  readonly profile: VisionProfile;
  readonly sampleId: string;
  readonly phase: VisionPhase;
  readonly repetitionIndex: number;
}
export interface AdapterAnalysis {
  readonly runStatus: VisionRunStatus;
  readonly observations: VisionObservations | null;
  readonly reasonCode: string | null;
  readonly reasonCodes: VisionReasonCodes;
  readonly evidence: VisionEvidence;
  readonly timings: { readonly preprocessMs: VisionMetric; readonly inferenceMs: VisionMetric; readonly postprocessMs: VisionMetric };
  /** Local debug only. Controller omits this from run records and exports. */
  readonly rawOutput?: string;
}
export interface VisionAdapter {
  readonly id: VisionAdapterId;
  prepare(context: PrepareContext): Promise<AdapterPreparation>;
  analyze(image: Blob, context: AnalyzeContext): Promise<AdapterAnalysis>;
  dispose(): Promise<void>;
}
export class VisionAdapterError extends Error {
  constructor(readonly status: Exclude<VisionRunStatus, "ok">, readonly reasonCode: string) {
    super(reasonCode);
    this.name = "VisionAdapterError";
  }
}

export interface VisionCandidate {
  readonly id: VisionAdapterId;
  readonly title: string;
  readonly subtitle: string;
  readonly estimatedBytes: number;
  readonly needsWebGPU: boolean;
  readonly description: string;
}
