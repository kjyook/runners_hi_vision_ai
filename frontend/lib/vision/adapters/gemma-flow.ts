import { VISION_AXES, VISION_PROFILE, axisRecord, observed, parseVisionObservations, type VisionProfile } from "@runners-high/contracts";
import type { AdapterAnalysis } from "../adapter";

/** The adapter supplies real browser model/processor operations; tests control failure boundaries. */
export interface GemmaTensor {
  readonly dims: readonly number[];
  readonly ort_tensor?: object;
  dispose(): void;
  slice(...slices: (null | [number | null, number | null])[]): GemmaTensor;
}
export interface GemmaImagePipeline {
  readImage(image: Blob): Promise<unknown>;
  chat(messages: { role: string; content: { type: string; text?: string }[] }[], options: { tokenize: false; enable_thinking: false; add_generation_prompt: true }): string;
  process(prompt: string, image: unknown, audio: null, options: { add_special_tokens: false }): Promise<Record<string, unknown>>;
  generate(inputs: Record<string, unknown>): Promise<unknown>;
  decode(tokens: GemmaTensor, options: { skip_special_tokens: true }): string[];
  now(): number;
}

export function matchesGemmaProfile(profile: VisionProfile): boolean {
  return profile.version === VISION_PROFILE.version && profile.prompt === VISION_PROFILE.prompt
    && profile.promptHash === VISION_PROFILE.promptHash && profile.maxNewTokens === VISION_PROFILE.maxNewTokens
    && profile.doSample === VISION_PROFILE.doSample && profile.enableThinking === VISION_PROFILE.enableThinking
    && profile.outputConstraint === VISION_PROFILE.outputConstraint
    && profile.inferenceTimeoutMs === VISION_PROFILE.inferenceTimeoutMs;
}

function isTensor(value: unknown): value is GemmaTensor {
  if (!value || typeof value !== "object") return false;
  const tensor = value as Partial<GemmaTensor>;
  return Array.isArray(tensor.dims) && typeof tensor.dispose === "function" && typeof tensor.slice === "function";
}

/** Dispose each owned tensor/storage once, without walking pixel arrays or masking a run result. */
export function disposeGemmaTensors(...values: unknown[]): void {
  const seen = new Set<object>();
  const storages = new Set<object>();
  function visit(value: unknown): void {
    if (!value || typeof value !== "object" || seen.has(value) || ArrayBuffer.isView(value)) return;
    seen.add(value);
    if (isTensor(value)) {
      const storage = value.ort_tensor ?? value;
      if (!storages.has(storage)) {
        storages.add(storage);
        try { value.dispose(); } catch { /* A lost GPU may already have invalidated the storage. */ }
      }
      return;
    }
    for (const item of Object.values(value)) visit(item);
  }
  for (const value of values) visit(value);
}

/** One fresh image and conversation per call. Never repair JSON, retry, or reuse a KV cache. */
export async function runGemmaImage(image: Blob, profile: VisionProfile, pipeline: GemmaImagePipeline): Promise<AdapterAnalysis> {
  let inputs: Record<string, unknown> | undefined;
  let output: unknown;
  let generated: GemmaTensor | undefined;
  const start = pipeline.now();
  try {
    const rawImage = await pipeline.readImage(image);
    const prompt = pipeline.chat([{ role: "user", content: [{ type: "image" }, { type: "text", text: profile.prompt }] }], { tokenize: false, enable_thinking: false, add_generation_prompt: true });
    inputs = await pipeline.process(prompt, rawImage, null, { add_special_tokens: false });
    const inferenceStart = pipeline.now();
    const inputIds = inputs.input_ids;
    // Reject text-only/malformed processor output before any model call.
    if (!isTensor(inputIds) || inputIds.dims.length !== 2 || inputIds.dims[0] !== 1 || !isTensor(inputs.pixel_values) || !isTensor(inputs.image_position_ids)) {
      throw new Error("gemma_image_processor_contract_invalid");
    }
    const promptLength = inputIds.dims[1];
    if (!Number.isInteger(promptLength) || !promptLength || promptLength < 1) throw new Error("gemma_prompt_length_invalid");
    output = await pipeline.generate({ ...inputs, max_new_tokens: profile.maxNewTokens, do_sample: false, return_dict_in_generate: false });
    const postprocessStart = pipeline.now();
    let rawOutput: string | undefined;
    if (isTensor(output) && output.dims.length === 2 && output.dims[0] === 1 && (output.dims[1] ?? 0) >= promptLength) {
      generated = output.slice(null, [promptLength, null]);
      const decoded = pipeline.decode(generated, { skip_special_tokens: true });
      if (decoded.length === 1 && typeof decoded[0] === "string") rawOutput = decoded[0];
    }
    const observations = rawOutput === undefined ? null : parseVisionObservations(rawOutput);
    const reasonCodes = axisRecord<string | null>(null);
    if (observations) for (const axis of VISION_AXES) if (observations[axis] === "unknown") reasonCodes[axis] = "unclear_visual_evidence";
    return {
      runStatus: observations ? "ok" : "invalid_output", observations,
      reasonCode: observations ? null : "gemma_observation_json_invalid",
      reasonCodes, evidence: axisRecord(null),
      timings: { preprocessMs: observed(inferenceStart - start), inferenceMs: observed(postprocessStart - inferenceStart), postprocessMs: observed(pipeline.now() - postprocessStart) },
      ...(rawOutput === undefined ? {} : { rawOutput }),
    };
  } finally {
    disposeGemmaTensors(inputs, output, generated);
  }
}
