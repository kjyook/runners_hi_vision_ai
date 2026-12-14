import type { FiveFactorObservation, FocusObservation, ModelProvenance, ObservationFailureReason } from "@runners-high/contracts";
import type { CaptureSessionBinding } from "../../lib/capture/types.ts";
import type { DeliveryOwner } from "./delivery-types.ts";

export interface StudentAnalysisAuthority {
  readonly owner: DeliveryOwner;
  readonly epoch: string;
  readonly binding: CaptureSessionBinding;
}
export type BehaviorModelIssue = "model_unconfigured" | "model_unavailable" | "model_error" | "unsupported_input" | "resource_limit" | "cancelled";
export interface BehaviorModelSnapshot {
  readonly phase: "idle" | "preparing" | "ready" | "error" | "destroyed";
  readonly model: ModelProvenance | null;
  readonly issue: BehaviorModelIssue | null;
}
export type BehaviorModelResult =
  | { readonly captureId: string; readonly status: "success"; readonly model: ModelProvenance; readonly factors: FiveFactorObservation }
  | { readonly captureId: string; readonly status: "failed"; readonly model: ModelProvenance; readonly reason: ObservationFailureReason };
export interface BehaviorModelRunner {
  getSnapshot(): BehaviorModelSnapshot;
  subscribe(listener: () => void): () => void;
  prepare(signal?: AbortSignal): Promise<boolean>;
  analyze(captureId: string, image: Blob, signal: AbortSignal): Promise<BehaviorModelResult>;
  stop(): void;
  destroy(): void;
}
/** No default B is selected. A future verified adapter must return this existing common wire. */
export interface FocusModelRunner {
  analyze(captureId: string, image: Blob, factors: FiveFactorObservation | null, signal: AbortSignal): Promise<FocusObservation>;
  stop(): void;
  destroy(): void;
}
