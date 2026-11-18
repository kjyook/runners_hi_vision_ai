import { validateObservationEnvelope } from "@runners-high/contracts";
import type { AnalysisPersistence } from "./analysis-pipeline.ts";
import type { StudyDetailStore } from "./study-detail-store.ts";

/** The interval path has no raw capture/analysis transport or DeliveryDispatcher entry. */
export function createStudyDetailPersistence(store: StudyDetailStore): AnalysisPersistence {
  return {
    async enqueueProduced(owner, produced, model) {
      const result = await store.putProduced(owner, produced, model);
      return { status: result.status, entry: { kind: "capture", owner, body: result.detail.capture } };
    },
    async enqueue(kind, owner, body) {
      if (kind !== "analysis") throw new Error("invalid_input");
      const checked = validateObservationEnvelope(body); if (!checked.ok) throw new Error("invalid_input");
      const result = await store.putAnalysis(owner, checked.value);
      return { status: result.status, entry: { kind, owner, body: result.detail.analysis! } };
    },
    async findAnalysis(owner, captureId) { return (await store.get(owner, captureId))?.analysis ?? null; },
    markUnavailable: (owner, captureId, reason) => store.markUnavailable(owner, captureId, reason),
  };
}
