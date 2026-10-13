import test from "node:test";
import assert from "node:assert/strict";
import { VISION_PROFILE, axisRecord } from "@runners-high/contracts";
import { decodeSmallVlmContinuation, interpretSmallVlmOutput, isSmallVlmProfile } from "./small-vlm-output.ts";

const timings = { preprocessMs: 2, inferenceMs: 15, postprocessMs: 1 };

test("generated-only decoding excludes a valid JSON object in the input and releases the continuation", () => {
  const textTokens = ["input-json", "input-suffix", "generated-invalid"];
  let releases = 0;
  const sequence = {
    dims: [1, 3],
    slice: (batch, [start, end]) => {
      assert.equal(batch, null);
      return { dims: [1, 1], slice: () => { throw new Error("unexpected second slice"); }, dispose: () => { releases++; }, tokens: textTokens.slice(start, end ?? undefined) };
    },
    dispose: () => { throw new Error("parent tensor remains owned by adapter"); },
  };
  const raw = decodeSmallVlmContinuation(sequence, 2, tokens => [tokens.tokens.join("")]);
  assert.equal(raw, "generated-invalid");
  assert.equal(releases, 1);
  const analysis = interpretSmallVlmOutput(raw, timings);
  assert.equal(analysis.runStatus, "invalid_output");
  assert.equal(analysis.observations, null);
  assert.deepEqual(analysis.evidence, axisRecord(null));
});

test("decoder exceptions still release the generated token tensor", () => {
  let releases = 0;
  const sequence = { dims: [1, 2], slice: () => ({ dims: [1, 1], slice: () => sequence, dispose: () => { releases++; } }), dispose() {} };
  assert.throws(() => decodeSmallVlmContinuation(sequence, 1, () => { throw new Error("decode failure"); }), /decode failure/);
  assert.equal(releases, 1);
});

test("a batch or truncated token sequence cannot masquerade as one image's continuation", () => {
  const sequence = { dims: [2, 3], slice: () => { throw new Error("must not decode"); }, dispose() {} };
  assert.throws(() => decodeSmallVlmContinuation(sequence, 1, () => []), /generation_shape_invalid/);
  assert.throws(() => decodeSmallVlmContinuation({ ...sequence, dims: [1, 1] }, 2, () => []), /generation_shape_invalid/);
});

test("all-axis abstention is an ok result with no invented evidence", () => {
  const result = interpretSmallVlmOutput(JSON.stringify(axisRecord("unknown")), timings);
  assert.equal(result.runStatus, "ok");
  assert.deepEqual(result.observations, axisRecord("unknown"));
  assert.deepEqual(result.reasonCodes, axisRecord("vlm_visual_evidence_unclear"));
  assert.deepEqual(result.evidence, axisRecord(null));
  assert.equal(result.timings.inferenceMs.value, 15);
});

test("fences, missing axes, and clipped JSON remain invalid outputs without repair", () => {
  for (const text of ["```json\n" + JSON.stringify(axisRecord("yes")) + "\n```", '{"person_visible":"yes"}', '{"person_visible":"yes"']) {
    const result = interpretSmallVlmOutput(text, timings);
    assert.equal(result.runStatus, "invalid_output");
    assert.equal(result.reasonCode, "small_vlm_observation_json_invalid");
    assert.equal(result.observations, null);
  }
});

test("the adapter refuses a changed prompt, sampling mode, or token budget under the approved profile", () => {
  assert.equal(isSmallVlmProfile(VISION_PROFILE), true);
  for (const changed of [{ prompt: "different question" }, { maxNewTokens: 256 }, { doSample: true }, { promptHash: "0".repeat(64) }]) {
    assert.equal(isSmallVlmProfile({ ...VISION_PROFILE, ...changed }), false);
  }
});
