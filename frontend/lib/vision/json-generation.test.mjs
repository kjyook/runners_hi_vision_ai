import test from "node:test";
import assert from "node:assert/strict";
import { TextEncoder } from "node:util";
import { VISION_AXES, parseVisionObservations } from "@runners-high/contracts";
import { JsonGenerationError, prepareVisionJsonGeneration } from "./json-generation.ts";

const VOCAB = 256;
const EOS = [200, 201];
const tokenizer = {
  encode(text, options) { assert.equal(options.add_special_tokens, false); return [...new TextEncoder().encode(text)]; },
  decode(ids, options) { assert.equal(options.skip_special_tokens, true); assert.equal(options.clean_up_tokenization_spaces, false); return String.fromCharCode(...ids.filter(id => !EOS.includes(id))); },
};
function candidates() {
  const texts = [];
  for (const a of ["yes", "no", "unknown"]) for (const b of ["yes", "no", "unknown"]) for (const c of ["yes", "no", "unknown"]) for (const d of ["yes", "no", "unknown"]) {
    texts.push(JSON.stringify(Object.fromEntries(VISION_AXES.map((axis, index) => [axis, [a, b, c, d][index]]))));
  }
  return texts;
}
function tensor(fill = 0) { return { type: "float32", dims: [1, VOCAB], data: new Float32Array(VOCAB).fill(fill) }; }
function mask(list, prefix, scores = tensor()) { return list._call([[9n, ...prefix.map(BigInt)]], scores); }
function walkPrefix(list, prefix) { for (let index = 0; index < prefix.length; index++) mask(list, prefix.slice(0, index)); }
function finiteIds(scores) { return [...scores.data.keys()].filter(id => Number.isFinite(scores.data[id])); }
function argmax(scores) { let best = 0; for (let id = 1; id < scores.data.length; id++) if (scores.data[id] > scores.data[best]) best = id; return best; }
async function prepared(overrides = {}) { return prepareVisionJsonGeneration(overrides.tokenizer ?? tokenizer, overrides.eos ?? EOS, overrides.max ?? 192, overrides.vocab ?? VOCAB); }
function code(reason) { return error => error instanceof JsonGenerationError && error.reasonCode === reason && error.message === reason; }

test("preparation validates 81 paths, hashes and frozen metadata without repeating work per image", async () => {
  let encodeN = 0, decodeN = 0;
  const counting = { encode(...args) { encodeN++; return tokenizer.encode(...args); }, decode(...args) { decodeN++; return tokenizer.decode(...args); } };
  const result = await prepared({ tokenizer: counting });
  assert.equal(result.metadata.pathsN, 81);
  assert.equal(result.metadata.strategy, "json-token-trie-v1");
  assert.equal(result.metadata.canonicalHash, "79e604d59512a2849e0676b7dbda101ed9b32b8b9b14ad0ff1237128ea83b5c1");
  assert.match(result.metadata.trieHash, /^[a-f0-9]{64}$/);
  assert.ok(result.metadata.maxTokens + 1 <= 192);
  assert.ok(Object.isFrozen(result) && Object.isFrozen(result.metadata) && Object.isFrozen(result.metadata.eosIds));
  assert.notEqual(result.createProcessors(1), result.createProcessors(1));
  assert.deepEqual([encodeN, decodeN], [81, 81]);
});

test("every one of 81 JSON paths stays available and only actual EOS is allowed at a completed path", async () => {
  const grammar = await prepared();
  const texts = candidates();
  for (const text of texts) {
    const path = tokenizer.encode(text, { add_special_tokens: false });
    const list = grammar.createProcessors(1);
    for (let index = 0; index < path.length; index++) {
      const scores = mask(list, path.slice(0, index));
      assert.ok(Number.isFinite(scores.data[path[index]]));
      for (const eos of EOS) assert.equal(scores.data[eos], -Infinity);
    }
    const terminal = mask(list, path);
    assert.deepEqual(finiteIds(terminal), EOS);
    assert.deepEqual(parseVisionObservations(tokenizer.decode([...path, EOS[0]], { skip_special_tokens: true, clean_up_tokenization_spaces: false })), JSON.parse(text));
  }
  for (const axis of VISION_AXES) assert.deepEqual(new Set(texts.map(text => JSON.parse(text)[axis])), new Set(["yes", "no", "unknown"]));
});

test("opposite logits select different values while forbidden prose is masked and allowed scores remain exact", async () => {
  const grammar = await prepared();
  const prefix = tokenizer.encode('{"person_visible":"', { add_special_tokens: false });
  const valueTokens = ["y", "n", "u"].map(text => text.charCodeAt(0));
  for (const winner of valueTokens) {
    const list = grammar.createProcessors(1);
    walkPrefix(list, prefix);
    const scores = tensor(-20);
    scores.data[33] = 1e6; // Invalid prose may have the highest unmasked score.
    valueTokens.forEach((id, index) => { scores.data[id] = index + 0.25; });
    scores.data[winner] = 10.5;
    const originals = valueTokens.map(id => scores.data[id]);
    const returned = mask(list, prefix, scores);
    assert.equal(returned, scores);
    assert.deepEqual(valueTokens.map(id => scores.data[id]), originals);
    assert.equal(scores.data[33], -Infinity);
    assert.equal(argmax(scores), winner);
  }
});

test("fresh processors isolate prompt prefixes and reject reuse, jumps, changed prompts or external prefixes", async () => {
  const grammar = await prepared();
  const first = grammar.createProcessors(1);
  mask(first, []);
  assert.throws(() => mask(first, []), code("json_constraint_generation_order_invalid"));
  const jumped = grammar.createProcessors(1);
  assert.throws(() => mask(jumped, [123]), code("json_constraint_generation_order_invalid"));
  const changed = grammar.createProcessors(1);
  mask(changed, []);
  assert.throws(() => changed._call([[10n, 123n]], tensor()), code("json_constraint_prompt_changed"));
  const outside = grammar.createProcessors(1);
  mask(outside, []);
  assert.throws(() => mask(outside, [33]), code("json_constraint_prefix_invalid"));
  const done = grammar.createProcessors(1);
  const path = tokenizer.encode(candidates()[0], { add_special_tokens: false });
  walkPrefix(done, path); mask(done, path);
  assert.throws(() => mask(done, [...path, EOS[0]]), code("json_constraint_prefix_invalid"));
  assert.ok(Number.isFinite(mask(grammar.createProcessors(1), []).data[123]));
});

test("input and logits type, batch, vocabulary and data sizes fail closed before masking", async () => {
  const grammar = await prepared();
  for (const scores of [null, { ...tensor(), type: "float16" }, { ...tensor(), dims: [2, VOCAB] }, { ...tensor(), dims: [1, VOCAB - 1] }, { ...tensor(), dims: [1, 1, VOCAB] }, { ...tensor(), data: new Float32Array(VOCAB - 1) }, { ...tensor(), data: new Float64Array(VOCAB) }]) {
    assert.throws(() => mask(grammar.createProcessors(1), [], scores), code("json_constraint_logits_shape_invalid"));
  }
  for (const [ids, reason] of [[null, "json_constraint_input_shape_invalid"], [[], "json_constraint_input_shape_invalid"], [[[9n], [9n]], "json_constraint_input_shape_invalid"], [[[]], "json_constraint_prefix_invalid"], [[[9]], "json_constraint_input_token_invalid"], [[[-1n]], "json_constraint_input_token_invalid"], [[[BigInt(VOCAB)]], "json_constraint_input_token_invalid"], [[Array(1)], "json_constraint_input_token_invalid"]]) {
    assert.throws(() => grammar.createProcessors(1)._call(ids, tensor()), code(reason));
  }
  for (const length of [0, -1, 1.5, NaN, Infinity]) assert.throws(() => grammar.createProcessors(length), code("json_constraint_prompt_length_invalid"));
});

test("NaN, positive Infinity and all allowed negative Infinity cannot fabricate a valid token", async () => {
  const grammar = await prepared();
  for (const value of [NaN, Infinity]) {
    const scores = tensor(); scores.data[33] = value;
    assert.throws(() => mask(grammar.createProcessors(1), [], scores), code("json_constraint_score_non_finite"));
  }
  assert.throws(() => mask(grammar.createProcessors(1), [], tensor(-Infinity)), code("json_constraint_no_finite_token"));
  const scores = tensor(); scores.data[33] = -Infinity;
  assert.ok(Number.isFinite(mask(grammar.createProcessors(1), [], scores).data[123]));
});

test("preparation rejects missing, repeated, noninteger or out-of-vocabulary effective EOS and invalid budgets", async () => {
  for (const eos of [null, undefined, [], [200, 200], [-1], [VOCAB], [1.2], [NaN], [Infinity], "200"]) {
    await assert.rejects(() => prepareVisionJsonGeneration(tokenizer, eos, 192, VOCAB), code("json_constraint_eos_invalid"));
  }
  for (const vocab of [0, -1, 1.5, NaN, Infinity]) await assert.rejects(() => prepared({ vocab }), code("json_constraint_vocabulary_invalid"));
  for (const max of [0, -1, 1.5, NaN, Infinity]) await assert.rejects(() => prepared({ max }), code("json_constraint_token_budget_invalid"));
  await assert.rejects(() => prepared({ max: 2 }), code("json_constraint_token_budget_exceeded"));
  await assert.rejects(() => prepareVisionJsonGeneration(null, EOS, 192, VOCAB), code("json_constraint_tokenizer_unavailable"));
});

test("tokenizer errors, invalid IDs, special EOS in JSON, duplicate paths and altered decode are rejected", async () => {
  await assert.rejects(() => prepared({ tokenizer: { ...tokenizer, encode() { throw new Error("private tokenizer text"); } } }), code("json_constraint_tokenizer_encode_failed"));
  await assert.rejects(() => prepared({ tokenizer: { ...tokenizer, decode() { throw new Error("private tokenizer text"); } } }), code("json_constraint_tokenizer_decode_failed"));
  for (const ids of [[], [-1], [VOCAB], [1.2], [NaN], [Infinity], ["123"], Array(1)]) {
    await assert.rejects(() => prepared({ tokenizer: { ...tokenizer, encode() { return ids; } } }), code("json_constraint_tokenizer_tokens_invalid"));
  }
  await assert.rejects(() => prepared({ eos: [123] }), code("json_constraint_eos_inside_json"));
  await assert.rejects(() => prepared({ tokenizer: { ...tokenizer, decode() { return "modified JSON"; } } }), code("json_constraint_roundtrip_mismatch"));
  let lastText;
  const duplicate = { encode(text) { lastText = text; return [123]; }, decode() { return lastText; } };
  await assert.rejects(() => prepared({ tokenizer: duplicate }), code("json_constraint_token_path_duplicate"));
  let pathN = 0;
  const prefixCollision = { encode(text) { lastText = text; return pathN++ === 0 ? [123] : [123, 124]; }, decode() { return lastText; } };
  await assert.rejects(() => prepared({ tokenizer: prefixCollision }), code("json_constraint_token_path_prefix_collision"));
});

test("EOS is selected by its existing score after JSON without overriding suppressed EOS", async () => {
  const grammar = await prepared();
  const path = tokenizer.encode(candidates()[0], { add_special_tokens: false });
  const list = grammar.createProcessors(1); walkPrefix(list, path);
  const scores = tensor(200); scores.data[EOS[0]] = -Infinity; scores.data[EOS[1]] = -4.25;
  mask(list, path, scores);
  assert.equal(scores.data[EOS[0]], -Infinity); assert.equal(scores.data[EOS[1]], -4.25); assert.equal(argmax(scores), EOS[1]);
});

test("EOS metadata is copied and hashes distinguish effective termination settings", async () => {
  const eosIds = [...EOS];
  const first = await prepared({ eos: eosIds });
  eosIds[0] = 202;
  assert.deepEqual(first.metadata.eosIds, EOS);
  const changed = await prepared({ eos: [202] });
  assert.equal(first.metadata.canonicalHash, changed.metadata.canonicalHash);
  assert.notEqual(first.metadata.trieHash, changed.metadata.trieHash);
});

test("missing or failing WebCrypto yields stable failure without private error text", async () => {
  const descriptor = Object.getOwnPropertyDescriptor(globalThis, "crypto");
  try {
    Object.defineProperty(globalThis, "crypto", { configurable: true, value: undefined });
    await assert.rejects(() => prepared(), code("json_constraint_webcrypto_unavailable"));
    Object.defineProperty(globalThis, "crypto", { configurable: true, value: { subtle: { digest() { throw new Error("private hash message"); } } } });
    await assert.rejects(() => prepared(), code("json_constraint_hash_failed"));
    Object.defineProperty(globalThis, "crypto", { configurable: true, value: { subtle: { async digest() { return new ArrayBuffer(1); } } } });
    await assert.rejects(() => prepared(), code("json_constraint_hash_failed"));
  } finally {
    if (descriptor) Object.defineProperty(globalThis, "crypto", descriptor);
    else Reflect.deleteProperty(globalThis, "crypto");
  }
});

test("budget includes EOS and a decoder cannot mutate the stored token paths", async () => {
  const baseline = await prepared();
  const exact = await prepared({ max: baseline.metadata.maxTokens + 1 });
  assert.equal(exact.metadata.maxTokens + 1, exact.metadata.maxNewTokens);
  await assert.rejects(() => prepared({ max: baseline.metadata.maxTokens }), code("json_constraint_token_budget_exceeded"));
  const mutating = { ...tokenizer, decode(ids, options) { const text = tokenizer.decode(ids, options); ids.push(33); return text; } };
  const grammar = await prepared({ tokenizer: mutating });
  assert.equal(grammar.metadata.trieHash, baseline.metadata.trieHash);
  assert.equal(grammar.metadata.maxTokens, baseline.metadata.maxTokens);
});
