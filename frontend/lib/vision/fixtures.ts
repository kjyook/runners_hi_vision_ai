import { axisRecord, estimated, observed, unavailable, type VisionAdapterId } from "@runners-high/contracts";
import type { AdapterAnalysis, AdapterPreparation, VisionAdapter } from "./adapter";

export const FIXTURE_IDS = ["ok", "unknown", "unsupported_axis", "load_error", "timeout", "invalid_output", "device_lost"] as const;
export type FixtureId = typeof FIXTURE_IDS[number];
export function createFixtureAdapter(id: VisionAdapterId, fixtureId: FixtureId = "ok"): VisionAdapter {
  let ready = false;
  return {
    id,
    async prepare(context): Promise<AdapterPreparation> {
      context.onProgress({ stage: "load", message: "FIXTURE: 실제 모델 다운로드 없음" });
      if (fixtureId === "load_error") throw Object.assign(new Error("fixture_load_error"), { status: "load_error", reasonCode: "fixture_load_error" });
      ready = true;
      return {
        modelRevision: "fixture-v1", runtime: { name: "contract-fixture", version: "1", device: "fixture", dtype: "none" },
        capabilities: { person_visible: true, head_down: true, phone_interaction: true, reading_or_writing: fixtureId !== "unsupported_axis" },
        assetMetrics: { fileBytesEstimate: estimated(0, "fixture_no_model"), downloadBytes: observed(0), cacheState: "not_checked", requestedFiles: [] },
        memoryMetrics: { javascriptHeapBytes: unavailable("fixture_not_measured"), gpuBytes: unavailable("fixture_not_measured") },
        inputPolicy: "contract-fixture; image not analyzed",
      };
    },
    async analyze(): Promise<AdapterAnalysis> {
      if (!ready) throw new Error("fixture_not_ready");
      if (fixtureId === "timeout") await new Promise((resolve) => setTimeout(resolve, 180_000));
      const timings = { preprocessMs: unavailable("fixture"), inferenceMs: unavailable("fixture"), postprocessMs: unavailable("fixture") };
      if (fixtureId === "invalid_output" || fixtureId === "device_lost") return { runStatus: fixtureId, observations: null, reasonCode: `fixture_${fixtureId}`, reasonCodes: axisRecord(null), evidence: axisRecord(null), timings };
      return {
        runStatus: "ok", observations: fixtureId === "unknown" ? axisRecord("unknown") : { person_visible: "yes", head_down: "no", phone_interaction: "unknown", reading_or_writing: "unknown" },
        reasonCode: null, reasonCodes: { person_visible: fixtureId === "unknown" ? "unclear_visual_evidence" : null, head_down: fixtureId === "unknown" ? "unclear_visual_evidence" : null, phone_interaction: "unclear_visual_evidence", reading_or_writing: fixtureId === "unsupported_axis" ? "unsupported_observation" : "unclear_visual_evidence" },
        evidence: axisRecord(null), timings,
      };
    },
    async dispose() { ready = false; },
  };
}
