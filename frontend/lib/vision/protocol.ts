import type { VisionAdapterId, VisionDeviceProfile, VisionProfile } from "@runners-high/contracts";
import type { AdapterAnalysis, AdapterPreparation, AdapterProgress, AnalyzeContext } from "./adapter";

export type VisionWorkerCommand =
  | { readonly type: "prepare"; readonly requestId: string; readonly adapterId: VisionAdapterId; readonly profile: VisionProfile; readonly deviceProfile: VisionDeviceProfile; readonly assetBaseUrl?: string; readonly useBrowserCache: boolean; readonly fixture: boolean }
  | { readonly type: "analyze"; readonly requestId: string; readonly image: Blob; readonly context: AnalyzeContext }
  | { readonly type: "dispose"; readonly requestId: string };

export type VisionWorkerResponse =
  | { readonly type: "progress"; readonly requestId: string; readonly progress: AdapterProgress }
  | { readonly type: "prepared"; readonly requestId: string; readonly preparation: AdapterPreparation }
  | { readonly type: "analyzed"; readonly requestId: string; readonly analysis: AdapterAnalysis }
  | { readonly type: "disposed"; readonly requestId: string }
  | { readonly type: "error"; readonly requestId: string; readonly status: string; readonly reasonCode: string };
