import test from "node:test";
import assert from "node:assert/strict";
import { VISION_PROFILE } from "@runners-high/contracts";
import { disposeGemmaTensors, matchesGemmaProfile, runGemmaImage } from "./gemma-flow.ts";

const valid = '{"person_visible":"yes","head_down":"unknown","phone_interaction":"no","reading_or_writing":"yes"}';
function tensor(dims, options = {}) {
  return { dims, ort_tensor: options.storage ?? {}, disposals: 0, slices: [], dispose() { this.disposals++; }, slice(...slices) { this.slices.push(slices); return options.generated; } };
}
function harness({ text = valid, generateError = null, decodeError = null, omitVision = false } = {}) {
  const generated = tensor([1, 20]);
  const output = tensor([1, 30], { generated });
  const inputs = { input_ids: tensor([1, 10]), attention_mask: tensor([1, 10]), pixel_values: tensor([1, 2520, 768]), image_position_ids: tensor([1, 2520, 2]), num_soft_tokens_per_image: [280] };
  if (omitVision) delete inputs.pixel_values;
  const calls = [];
  let clock = 0;
  const pipeline = {
    readImage(image) { calls.push({ type: "image", image }); return Promise.resolve({ source: image }); },
    chat(messages, options) { calls.push({ type: "chat", messages, options }); return "TOKENIZED_IMAGE_PROMPT"; },
    process(prompt, image, audio, options) { calls.push({ type: "process", prompt, image, audio, options }); return Promise.resolve(inputs); },
    generate(options) { calls.push({ type: "generate", options }); return generateError ? Promise.reject(generateError) : Promise.resolve(output); },
    decode(tokens, options) { calls.push({ type: "decode", tokens, options }); if (decodeError) throw decodeError; return [text]; },
    now() { return clock += 5; },
  };
  return { pipeline, inputs, output, generated, calls };
}
const image = new globalThis.Blob(["local image bytes"], { type: "image/jpeg" });

test("canonical profile rejects changed prompt text even with an unchanged claimed hash", () => {
  assert.equal(matchesGemmaProfile({ ...VISION_PROFILE }), true);
  assert.equal(matchesGemmaProfile({ ...VISION_PROFILE, prompt: "A different instruction" }), false);
  for (const [key, value] of Object.entries({ version: "other", promptHash: "0".repeat(64), maxNewTokens: 193, doSample: true, enableThinking: true, inferenceTimeoutMs: 60_000 })) {
    assert.equal(matchesGemmaProfile({ ...VISION_PROFILE, [key]: value }), false);
  }
});

test("Gemma binds the image before the unchanged common question and decodes only new tokens", async () => {
  const h = harness();
  const result = await runGemmaImage(image, VISION_PROFILE, h.pipeline);
  assert.equal(result.runStatus, "ok");
  assert.equal(result.observations.head_down, "unknown");
  assert.equal(result.reasonCodes.head_down, "unclear_visual_evidence");
  assert.deepEqual(result.evidence, { person_visible: null, head_down: null, phone_interaction: null, reading_or_writing: null });
  const chat = h.calls.find(call => call.type === "chat");
  assert.deepEqual(chat.messages, [{ role: "user", content: [{ type: "image" }, { type: "text", text: VISION_PROFILE.prompt }] }]);
  assert.deepEqual(chat.options, { tokenize: false, enable_thinking: false, add_generation_prompt: true });
  const process = h.calls.find(call => call.type === "process");
  assert.equal(process.image.source, image);
  assert.equal(process.audio, null);
  assert.deepEqual(process.options, { add_special_tokens: false });
  const generate = h.calls.find(call => call.type === "generate");
  assert.equal(generate.options.max_new_tokens, 192);
  assert.equal(generate.options.do_sample, false);
  assert.equal(generate.options.return_dict_in_generate, false);
  assert.equal("past_key_values" in generate.options, false);
  assert.deepEqual(h.output.slices, [[null, [10, null]]]);
  assert.equal(h.calls.find(call => call.type === "decode").tokens, h.generated);
  for (const value of [...Object.values(h.inputs), h.output, h.generated]) if (value.dispose) assert.equal(value.disposals, 1);
});

test("fenced, truncated and non-JSON model text remains invalid_output with no invented observation", async () => {
  for (const text of ["```json\n" + valid + "\n```", valid.slice(0, -2), "Student is focused.", '{"person_visible":"yes"}']) {
    const h = harness({ text });
    const result = await runGemmaImage(image, VISION_PROFILE, h.pipeline);
    assert.equal(result.runStatus, "invalid_output");
    assert.equal(result.observations, null);
    assert.equal(result.reasonCode, "gemma_observation_json_invalid");
    assert.equal(result.rawOutput, text);
    assert.equal(h.calls.filter(call => call.type === "generate").length, 1);
    assert.equal(h.generated.disposals, 1);
  }
});

test("generation failure still frees all owned input tensors and does not retry", async () => {
  const failure = new Error("GPUDevice lost");
  const h = harness({ generateError: failure });
  await assert.rejects(runGemmaImage(image, VISION_PROFILE, h.pipeline), error => error === failure);
  for (const value of Object.values(h.inputs)) if (value.dispose) assert.equal(value.disposals, 1);
  assert.equal(h.calls.filter(call => call.type === "generate").length, 1);
  assert.equal(h.calls.filter(call => call.type === "decode").length, 0);
});

test("decode failure frees the sequence and slice as well as processor inputs", async () => {
  const h = harness({ decodeError: new Error("decode failed") });
  await assert.rejects(runGemmaImage(image, VISION_PROFILE, h.pipeline), /decode failed/);
  assert.equal(h.output.disposals, 1);
  assert.equal(h.generated.disposals, 1);
  assert.equal(h.inputs.pixel_values.disposals, 1);
});

test("a processor that silently omits image tensors is rejected before generation", async () => {
  const h = harness({ omitVision: true });
  await assert.rejects(runGemmaImage(image, VISION_PROFILE, h.pipeline), /gemma_image_processor_contract_invalid/);
  assert.equal(h.calls.filter(call => call.type === "generate").length, 0);
  assert.equal(h.inputs.input_ids.disposals, 1);
});

test("disposal handles aliases, cyclic containers and lost-device cleanup without double free", () => {
  const storage = {};
  const first = tensor([1], { storage });
  const alias = tensor([1], { storage });
  const lost = tensor([1]);
  lost.dispose = () => { lost.disposals++; throw new Error("buffer invalidated"); };
  const owner = { first, alias, lost, pixels: new Uint8Array(1024) };
  owner.self = owner;
  disposeGemmaTensors(owner, first);
  assert.equal(first.disposals + alias.disposals, 1);
  assert.equal(lost.disposals, 1);
});
