import { VISION_PROFILE, axisRecord, observed, parseVisionObservations, type VisionProfile } from "@runners-high/contracts";
import type { AdapterAnalysis } from "../adapter";

/** The approved experiment has one profile; changes need a newly recorded profile. */
export function isSmallVlmProfile(profile: VisionProfile): boolean {
  return profile.version === VISION_PROFILE.version
    && profile.prompt === VISION_PROFILE.prompt
    && profile.promptHash === VISION_PROFILE.promptHash
    && profile.maxNewTokens === VISION_PROFILE.maxNewTokens
    && profile.doSample === VISION_PROFILE.doSample
    && profile.enableThinking === VISION_PROFILE.enableThinking
    && profile.outputConstraint === VISION_PROFILE.outputConstraint
    && profile.inferenceTimeoutMs === VISION_PROFILE.inferenceTimeoutMs;
}

interface ContinuationTensor<T> {
  readonly dims: readonly number[];
  slice(...ranges: (number | number[] | null)[]): T;
  dispose(): void;
}

/** Decode only newly generated tokens, never a JSON object echoed in the prompt. */
export function decodeSmallVlmContinuation<T extends ContinuationTensor<T>>(
  sequences: T,
  promptTokenN: number,
  decode: (continuation: T) => readonly string[],
): string {
  const sequenceTokenN = sequences.dims[1];
  if (sequences.dims.length !== 2 || sequences.dims[0] !== 1
    || !Number.isInteger(promptTokenN) || promptTokenN < 1
    || typeof sequenceTokenN !== "number" || !Number.isInteger(sequenceTokenN)
    || sequenceTokenN < promptTokenN) {
    throw new RangeError("small_vlm_generation_shape_invalid");
  }
  const continuation = sequences.slice(null, [promptTokenN, sequenceTokenN]);
  try {
    return decode(continuation)[0] ?? "";
  } finally {
    continuation.dispose();
  }
}

export function interpretSmallVlmOutput(
  rawOutput: string,
  durations: { readonly preprocessMs: number; readonly inferenceMs: number; readonly postprocessMs: number },
): AdapterAnalysis {
  const observations = parseVisionObservations(rawOutput);
  return {
    runStatus: observations === null ? "invalid_output" : "ok",
    observations,
    reasonCode: observations === null ? "small_vlm_observation_json_invalid" : null,
    reasonCodes: observations === null ? axisRecord(null) : {
      person_visible: observations.person_visible === "unknown" ? "vlm_visual_evidence_unclear" : null,
      head_down: observations.head_down === "unknown" ? "vlm_visual_evidence_unclear" : null,
      phone_interaction: observations.phone_interaction === "unknown" ? "vlm_visual_evidence_unclear" : null,
      reading_or_writing: observations.reading_or_writing === "unknown" ? "vlm_visual_evidence_unclear" : null,
    },
    evidence: axisRecord(null),
    timings: {
      preprocessMs: observed(durations.preprocessMs),
      inferenceMs: observed(durations.inferenceMs),
      postprocessMs: observed(durations.postprocessMs),
    },
    rawOutput,
  };
}
