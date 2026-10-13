import { VISION_AXES, axisRecord, isVisionObservations, type VisionObservations, type VisionPhase } from "@runners-high/contracts";

export const VISION_SAMPLE_HISTORY_KEY = "vision-lab.sample-history.v1";
export interface SampleHistoryFlags {
  readonly analysisStarted: boolean;
  readonly outputExposed: boolean;
  readonly preparationReserved: boolean;
}
export type VisionSampleHistory = Readonly<Record<string, SampleHistoryFlags>>;
const EMPTY_HISTORY_FLAGS: SampleHistoryFlags = { analysisStarted: false, outputExposed: false, preparationReserved: false };

/** Persistence holds hashes/status only, never photos, labels, filenames or IDs. */
export function parseVisionSampleHistory(serialized: string | null): VisionSampleHistory {
  if (serialized === null) return {};
  const parsed: unknown = JSON.parse(serialized);
  if (typeof parsed !== "object" || parsed === null || !("version" in parsed) || parsed.version !== 1 || !("entries" in parsed) || typeof parsed.entries !== "object" || parsed.entries === null || Array.isArray(parsed.entries)) throw new Error("sample_history_invalid");
  const history: Record<string, SampleHistoryFlags> = {};
  for (const [key, flags] of Object.entries(parsed.entries)) {
    if (!/^(image|group):[a-f0-9]{64}$/.test(key) || typeof flags !== "object" || flags === null || !("analysisStarted" in flags) || !("outputExposed" in flags) || !("preparationReserved" in flags) || typeof flags.analysisStarted !== "boolean" || typeof flags.outputExposed !== "boolean" || typeof flags.preparationReserved !== "boolean") throw new Error("sample_history_invalid");
    history[key] = { analysisStarted: flags.analysisStarted, outputExposed: flags.outputExposed, preparationReserved: flags.preparationReserved };
  }
  return history;
}
export function serializeVisionSampleHistory(history: VisionSampleHistory): string {
  const entries = Object.fromEntries(Object.entries(history).map(([key, flags]) => [key, { analysisStarted: flags.analysisStarted, outputExposed: flags.outputExposed, preparationReserved: flags.preparationReserved }]));
  const serialized = JSON.stringify({ version: 1, entries });
  parseVisionSampleHistory(serialized);
  return serialized;
}
type SampleHistoryIdentity = Pick<VisionSample, "sha256" | "historyGroupHash">;
function sampleHistoryKeys(sample: SampleHistoryIdentity): readonly string[] { return [`image:${sample.sha256}`, `group:${sample.historyGroupHash}`]; }
function mergeFlags(left: SampleHistoryFlags, right: Partial<SampleHistoryFlags>): SampleHistoryFlags { return { analysisStarted: left.analysisStarted || right.analysisStarted === true, outputExposed: left.outputExposed || right.outputExposed === true, preparationReserved: left.preparationReserved || right.preparationReserved === true }; }
export function getSampleHistory(sample: SampleHistoryIdentity, history: VisionSampleHistory): SampleHistoryFlags {
  return sampleHistoryKeys(sample).reduce((flags, key) => mergeFlags(flags, history[key] ?? EMPTY_HISTORY_FLAGS), EMPTY_HISTORY_FLAGS);
}
export function markSampleHistory(history: VisionSampleHistory, sample: SampleHistoryIdentity, flags: Partial<SampleHistoryFlags>): VisionSampleHistory {
  const next = { ...history };
  const merged = mergeFlags(getSampleHistory(sample, history), flags);
  for (const key of sampleHistoryKeys(sample)) next[key] = merged;
  return next;
}
export function markSampleAnalysisStart(history: VisionSampleHistory, sample: SampleHistoryIdentity, phase: VisionPhase): VisionSampleHistory {
  return markSampleHistory(history, sample, { analysisStarted: true, preparationReserved: phase === "preparation" || phase === "warmup" });
}
export function canEditSampleGroundTruth(sample: SampleHistoryIdentity, history: VisionSampleHistory): boolean {
  const flags = getSampleHistory(sample, history);
  return !flags.analysisStarted && !flags.outputExposed;
}
export function canChangeSampleSplit(sample: SampleHistoryIdentity, split: VisionSample["split"], history: VisionSampleHistory): boolean {
  return canEditSampleGroundTruth(sample, history) && !(split === "evaluation" && getSampleHistory(sample, history).preparationReserved);
}
export function applySampleHistory(samples: readonly VisionSample[], history: VisionSampleHistory): VisionSample[] {
  return samples.map((sample) => getSampleHistory(sample, history).preparationReserved ? { ...sample, split: "preparation" } : sample);
}

export interface SampleBatchHandle { readonly token: number; readonly datasetEpoch: number }
/** Synchronous ownership guards remain effective before React has rendered. */
export class VisionSampleInputLifecycle {
  private sequence = 0;
  private datasetEpoch = 0;
  private inputToken: number | null = null;
  private batchToken: number | null = null;
  isReading(): boolean { return this.inputToken !== null; }
  beginInput(): number | null {
    if (this.inputToken !== null || this.batchToken !== null) return null;
    this.inputToken = ++this.sequence;
    return this.inputToken;
  }
  finishInput(token: number): boolean {
    if (this.inputToken !== token) return false;
    this.inputToken = null;
    return true;
  }
  replaceDataset(): void { ++this.datasetEpoch; this.batchToken = null; }
  beginBatch(): SampleBatchHandle | null {
    if (this.inputToken !== null || this.batchToken !== null) return null;
    this.batchToken = ++this.sequence;
    return { token: this.batchToken, datasetEpoch: this.datasetEpoch };
  }
  isCurrentDataset(handle: SampleBatchHandle): boolean { return this.datasetEpoch === handle.datasetEpoch; }
  isCurrentBatch(handle: SampleBatchHandle): boolean { return this.inputToken === null && this.batchToken === handle.token && this.isCurrentDataset(handle); }
  finishBatch(handle: SampleBatchHandle): void { if (this.batchToken === handle.token) this.batchToken = null; }
  invalidateBatch(): void { this.batchToken = null; }
}

export interface VisionSample {
  readonly id: string;
  readonly image: Blob;
  readonly previewUrl: string;
  readonly width: number | null;
  readonly height: number | null;
  readonly inputError: string | null;
  readonly split: "preparation" | "evaluation";
  readonly groupId: string;
  readonly sha256: string;
  readonly historyGroupHash: string;
  readonly historySeed: Partial<SampleHistoryFlags>;
  readonly groundTruth: VisionObservations;
  readonly labelSource: "unlabelled" | "human" | "provided";
  readonly labelAvailability: Readonly<Record<keyof VisionObservations, boolean>>;
  readonly labelProvenance: Readonly<Record<keyof VisionObservations, string | null>>;
}
export async function createVisionSample(image: Blob, id: string, metadata: Partial<Pick<VisionSample, "split" | "groupId" | "groundTruth" | "labelSource" | "labelAvailability" | "labelProvenance" | "historySeed">> = {}): Promise<VisionSample> {
  let width: number | null = null;
  let height: number | null = null;
  let inputError: string | null = null;
  try {
    if (!image.size || !image.type.startsWith("image/")) throw new Error("invalid_image_type");
    const decoded = await createImageBitmap(image);
    width = decoded.width; height = decoded.height; decoded.close();
    if (!width || !height) inputError = "empty_image";
  } catch { inputError = "image_decode_failed"; }
  const hash = await crypto.subtle.digest("SHA-256", await image.arrayBuffer());
  const sha256 = Array.from(new Uint8Array(hash), (byte) => byte.toString(16).padStart(2, "0")).join("");
  const groupId = metadata.groupId ?? id;
  // Anonymous local-file sequence IDs are reused for a fresh input set. They do
  // not identify the same subject/group; new content must receive a fresh key.
  const groupDigest = groupId === id ? null : await crypto.subtle.digest("SHA-256", new TextEncoder().encode(`vision-group-v1:${groupId}`));
  const historyGroupHash = groupDigest === null ? sha256 : Array.from(new Uint8Array(groupDigest), (byte) => byte.toString(16).padStart(2, "0")).join("");
  return { id, image, previewUrl: URL.createObjectURL(image), width, height, inputError, split: metadata.split ?? "evaluation", groupId, sha256, historyGroupHash, historySeed: metadata.historySeed ?? {}, groundTruth: metadata.groundTruth ?? axisRecord("unknown"), labelSource: metadata.labelSource ?? "unlabelled", labelAvailability: metadata.labelAvailability ?? axisRecord(false), labelProvenance: metadata.labelProvenance ?? axisRecord(null) };
}
export function releaseVisionSamples(samples: readonly VisionSample[]): void { for (const sample of samples) URL.revokeObjectURL(sample.previewUrl); }

export async function fetchVisionSamples(assetBaseUrl: string): Promise<VisionSample[]> {
  const base = new URL(assetBaseUrl || "http://127.0.0.1:8765/");
  const response = await fetch(new URL("dataset/manifest.json", base));
  if (!response.ok) throw new Error("manifest_fetch_failed");
  const manifest: unknown = await response.json();
  const entries = typeof manifest === "object" && manifest !== null && "samples" in manifest ? (manifest as { samples: unknown }).samples : null;
  if (!Array.isArray(entries) || !entries.length) throw new Error("manifest_samples_missing");
  const samples: VisionSample[] = [];
  const ids = new Set<string>();
  try {
    for (const entry of entries) {
      if (typeof entry !== "object" || entry === null) throw new Error("manifest_sample_invalid");
      const data = entry as Record<string, unknown>;
      const id = typeof data.sampleId === "string" ? data.sampleId : typeof data.id === "string" ? data.id : "";
      if (!/^sample-[a-zA-Z0-9-]+$/.test(id) || ids.has(id)) throw new Error("manifest_sample_id_invalid");
      ids.add(id);
      const path = typeof data.imageUrl === "string" ? data.imageUrl : typeof data.file === "string" ? data.file : `dataset/samples/${id}.jpg`;
      const imageUrl = new URL(path, base);
      if (imageUrl.origin !== base.origin) throw new Error("manifest_image_origin_mismatch");
      const imageResponse = await fetch(imageUrl);
      if (!imageResponse.ok) throw new Error("manifest_image_fetch_failed");
      const suppliedGroundTruth = isVisionObservations(data.groundTruth) ? data.groundTruth : null;
      const groundTruth: VisionObservations = suppliedGroundTruth ?? axisRecord("unknown" as const);
      const available = typeof data.labelAvailability === "object" && data.labelAvailability !== null ? data.labelAvailability as Record<string, unknown> : {};
      const provenance = typeof data.labelProvenance === "object" && data.labelProvenance !== null ? data.labelProvenance as Record<string, unknown> : {};
      // Fallback unknown values are placeholders, not annotated unknown truth.
      // Availability and provenance claims require a valid observation record.
      const labelAvailability = suppliedGroundTruth === null ? axisRecord(false) : { person_visible: available.person_visible === true, head_down: available.head_down === true, phone_interaction: available.phone_interaction === true, reading_or_writing: available.reading_or_writing === true };
      const labelProvenance = suppliedGroundTruth === null ? axisRecord<string | null>(null) : { person_visible: typeof provenance.person_visible === "string" ? provenance.person_visible : null, head_down: typeof provenance.head_down === "string" ? provenance.head_down : null, phone_interaction: typeof provenance.phone_interaction === "string" ? provenance.phone_interaction : null, reading_or_writing: typeof provenance.reading_or_writing === "string" ? provenance.reading_or_writing : null };
      // Preserve an explicit complete before-output review record; this is the
      // provider's provenance claim, not a verification of service accuracy.
      const beforeOutputHuman = data.labelSource === "human" && VISION_AXES.every((axis) => labelAvailability[axis] && labelProvenance[axis] === "human_visual_label_before_output");
      const labelSource = suppliedGroundTruth === null ? "unlabelled" : beforeOutputHuman ? "human" : "provided";
      const past = typeof data.historySeed === "object" && data.historySeed !== null ? data.historySeed as Record<string, unknown> : {};
      const historySeed = { analysisStarted: past.analysisStarted === true, outputExposed: past.outputExposed === true, preparationReserved: past.preparationReserved === true };
      const sample = await createVisionSample(await imageResponse.blob(), id, { split: data.split === "preparation" ? "preparation" : "evaluation", groupId: typeof data.groupId === "string" && /^[a-zA-Z0-9-]+$/.test(data.groupId) ? data.groupId : id, groundTruth, labelSource, labelAvailability, labelProvenance, historySeed });
      if (typeof data.sha256 === "string" && data.sha256 !== sample.sha256) { URL.revokeObjectURL(sample.previewUrl); throw new Error("manifest_image_hash_mismatch"); }
      samples.push(sample);
    }
    const groups = new Map<string, string>();
    for (const sample of samples) { const split = groups.get(sample.groupId); if (split && split !== sample.split) throw new Error("manifest_group_split_leakage"); groups.set(sample.groupId, sample.split); }
    return samples;
  } catch (error) { releaseVisionSamples(samples); throw error; }
}
