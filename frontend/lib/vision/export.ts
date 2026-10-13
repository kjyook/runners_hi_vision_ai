import { exportVisionRun, type VisionAdapterId, type VisionDeviceProfile, type VisionPhase, type VisionRunResult } from "@runners-high/contracts";
import type { VisionSample } from "./samples";
import type { AdapterPreparation } from "./adapter";

export interface VisionBatch {
  readonly id: string;
  readonly adapterId: VisionAdapterId;
  readonly source: "actual" | "fixture";
  readonly phase: VisionPhase;
  readonly repetitionN: number;
  readonly sampleIds: readonly string[];
  readonly startedAt: string;
  readonly runIds: readonly string[];
  readonly state: "running" | "complete" | "interrupted";
  readonly prepareAttemptId?: string;
}
export interface VisionPrepareAttempt {
  readonly id: string;
  readonly adapterId: VisionAdapterId;
  readonly source: "actual" | "fixture";
  readonly startedAt: string;
  readonly prepareMs: number;
  readonly status: string;
  readonly reasonCode: string | null;
  readonly cacheRequested: boolean;
  readonly assetSource: "official-remote" | "local-mirror" | "custom";
  readonly preparation: AdapterPreparation | null;
  readonly deviceProfile?: VisionDeviceProfile;
  readonly profileVersion?: string;
  readonly promptHash?: string;
}
export interface VisionExportContext {
  readonly deviceProfile: VisionDeviceProfile | null;
  readonly preparationState: string | null;
  readonly currentPreparation: AdapterPreparation | null;
  readonly storageEstimate: { readonly usage: number | null; readonly quota: number | null; readonly reason: string | null } | null;
}
function exportPreparation(preparation: AdapterPreparation | null) {
  return preparation ? { modelRevision: preparation.modelRevision, runtime: preparation.runtime, capabilities: preparation.capabilities, assetMetrics: preparation.assetMetrics, memoryMetrics: preparation.memoryMetrics, inputPolicy: preparation.inputPolicy } : null;
}
export function exportVisionExperiment(samples: readonly VisionSample[], runs: readonly VisionRunResult[], batches: readonly VisionBatch[], preparations: readonly VisionPrepareAttempt[] = [], context: VisionExportContext = { deviceProfile: null, preparationState: null, currentPreparation: null, storageEstimate: null }) {
  return {
    exportVersion: "1.0.0",
    note: "관찰 실험; 집중도/학원 표본/태블릿 성능은 별도 미측정. 사진·원래 파일명·원시 생성문 제외.",
    context: { deviceProfile: context.deviceProfile, preparationState: context.preparationState, currentPreparation: exportPreparation(context.currentPreparation), storageEstimate: context.storageEstimate },
    samples: samples.map((sample) => ({ sampleId: sample.id, groupId: sample.groupId, split: sample.split, sha256: sample.sha256, width: sample.width, height: sample.height, inputStatus: sample.inputError ? "input_error" : "ok", groundTruth: sample.groundTruth, labelSource: sample.labelSource, labelAvailability: sample.labelAvailability, labelProvenance: sample.labelProvenance })),
    batches: batches.map((batch) => ({ id: batch.id, adapterId: batch.adapterId, source: batch.source, phase: batch.phase, repetitionN: batch.repetitionN, sampleIds: batch.sampleIds, startedAt: batch.startedAt, runIds: batch.runIds, state: batch.state, prepareAttemptId: batch.prepareAttemptId ?? null, prepareLinkReason: batch.prepareAttemptId ? null : "not_recorded", sampleN: batch.sampleIds.length, plannedRunN: batch.sampleIds.length * batch.repetitionN, attemptN: batch.runIds.length, notAttemptedN: batch.sampleIds.length * batch.repetitionN - batch.runIds.length })),
    preparations: preparations.map((entry) => ({ id: entry.id, adapterId: entry.adapterId, source: entry.source, startedAt: entry.startedAt, prepareMs: entry.prepareMs, status: entry.status, reasonCode: entry.reasonCode, cacheRequested: entry.cacheRequested, assetSource: entry.assetSource, deviceProfile: entry.deviceProfile ?? null, profileVersion: entry.profileVersion ?? null, promptHash: entry.promptHash ?? null, preparation: exportPreparation(entry.preparation) })),
    runs: runs.map(exportVisionRun),
  };
}
function csvCell(value: unknown): string {
  const text = value === null || value === undefined ? "" : String(value);
  // CSV opened in a spreadsheet must never evaluate a user supplied expression.
  const safe = /^[=+\-@\t\r]/.test(text) ? `'${text}` : text;
  return `"${safe.replaceAll('"', '""')}"`;
}
export type VisionExperimentExport = ReturnType<typeof exportVisionExperiment>;

/** CSV uses the very same normalized source as JSON; payloads are lossless. */
export function visionRunsCsv(experiment: VisionExperimentExport): string {
  const columns = ["recordType", "recordId", "adapterId", "source", "phase", "batchIds", "prepareAttemptId", "sampleId", "repetitionIndex", "runStatus", "reasonCode", "sampleN", "plannedRunN", "attemptN", "notAttemptedN", "payloadJson"];
  const rows: unknown[][] = [];
  const blank = (type: string, id: string, payload: unknown) => [type, id, "", "", "", "", "", "", "", "", "", "", "", "", "", JSON.stringify(payload)];
  rows.push(blank("experiment", "experiment", { exportVersion: experiment.exportVersion, note: experiment.note, context: experiment.context }));
  for (const sample of experiment.samples) {
    const row = blank("sample", sample.sampleId, sample);
    row[7] = sample.sampleId; row[9] = sample.inputStatus;
    rows.push(row);
  }
  for (const batch of experiment.batches) rows.push(["batch", batch.id, batch.adapterId, batch.source, batch.phase, JSON.stringify([batch.id]), batch.prepareAttemptId, "", "", batch.state, batch.prepareLinkReason, batch.sampleN, batch.plannedRunN, batch.attemptN, batch.notAttemptedN, JSON.stringify(batch)]);
  for (const entry of experiment.preparations) rows.push(["preparation", entry.id, entry.adapterId, entry.source, "preparation", JSON.stringify(experiment.batches.filter((batch) => batch.prepareAttemptId === entry.id).map((batch) => batch.id)), entry.id, "", "", entry.status, entry.reasonCode, "", "", "", "", JSON.stringify(entry)]);
  for (const run of experiment.runs) {
    const batches = experiment.batches.filter((batch) => batch.runIds.includes(run.runId));
    const prepareIds = [...new Set(batches.map((batch) => batch.prepareAttemptId).filter((id) => id !== null))];
    rows.push(["run", run.runId, run.adapterId, run.source, run.phase, JSON.stringify(batches.map((batch) => batch.id)), JSON.stringify(prepareIds), run.sampleId, run.repetitionIndex, run.runStatus, run.reasonCode, "", "", "", "", JSON.stringify(run)]);
  }
  return [columns, ...rows].map((row) => row.map(csvCell).join(",")).join("\r\n");
}
