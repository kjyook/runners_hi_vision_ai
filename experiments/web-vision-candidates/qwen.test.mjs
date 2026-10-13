import test from "node:test";
import assert from "node:assert/strict";
import { readFile, writeFile, mkdir, mkdtemp, rm } from "node:fs/promises";
import { createHash } from "node:crypto";
import { fileURLToPath } from "node:url";
import { join } from "node:path";
import { AXES, PROFILE, analyze, buildConversation, dispose, extractContinuation, parseObservationText, profileMatches } from "./qwen.mjs";
import { FILES, MODEL_ID, MODEL_REVISION, validateMetadata, verifyFile } from "./qwen-fetch.mjs";

const yes = Object.fromEntries(AXES.map(axis => [axis, "yes"]));
const unknown = Object.fromEntries(AXES.map(axis => [axis, "unknown"]));

test("valid enum JSON and ordinary JSON whitespace preserve observations", () => {
  const values = { person_visible: "yes", head_down: "unknown", phone_interaction: "no", reading_or_writing: "yes" };
  assert.deepEqual(parseObservationText("\n " + JSON.stringify(values) + "\t"), values);
});

test("all unknown remains a successful parse rather than fabricated no", () => {
  assert.deepEqual(parseObservationText(JSON.stringify(unknown)), unknown);
});

test("JSON property order does not change the observation contract", () => {
  assert.deepEqual(parseObservationText('{"reading_or_writing":"yes","phone_interaction":"yes","head_down":"yes","person_visible":"yes"}'), yes);
});

test("extra and missing observation keys are rejected", () => {
  assert.throws(() => parseObservationText(JSON.stringify({ ...yes, reason: "good" })), { reasonCode: "qwen_json_keys" });
  const { head_down: omitted, ...partial } = yes;
  assert.equal(omitted, "yes");
  assert.throws(() => parseObservationText(JSON.stringify(partial)), { reasonCode: "qwen_json_keys" });
});

test("confidence, boolean, null and case variations are not coerced into enums", () => {
  for (const value of [true, null, 0.9, "YES", "Yes", "unclear", {}]) {
    assert.throws(() => parseObservationText(JSON.stringify({ ...yes, person_visible: value })), { reasonCode: "qwen_json_value" });
  }
});

test("Markdown, explanatory prefixes, thinking text and multiple objects are not repaired", () => {
  const text = JSON.stringify(yes);
  for (const raw of ["```json\n" + text + "\n```", "The answer is " + text, "<think>look</think>" + text, text + "\n" + text, "\uFEFF" + text]) {
    assert.throws(() => parseObservationText(raw), { reasonCode: "qwen_json_syntax" });
  }
});

test("non-object JSON and non-text outputs are rejected", () => {
  for (const raw of ["null", '"yes"', "[]", "0", "true"]) assert.throws(() => parseObservationText(raw), { reasonCode: "qwen_json_object_required" });
  assert.throws(() => parseObservationText(null), { reasonCode: "qwen_json_not_string" });
});

test("duplicate keys cannot silently replace an earlier model prediction", () => {
  const raw = '{"person_visible":"no","person_visible":"yes","head_down":"yes","phone_interaction":"yes","reading_or_writing":"yes"}';
  assert.throws(() => parseObservationText(raw), { reasonCode: "qwen_json_duplicate_key" });
});

test("duplicate escaped-equivalent keys are also rejected", () => {
  const raw = '{"person_visible":"no","person\\u005fvisible":"yes","head_down":"yes","phone_interaction":"yes","reading_or_writing":"yes"}';
  assert.throws(() => parseObservationText(raw), { reasonCode: "qwen_json_duplicate_key" });
});

test("continuation excludes the complete input prefix and retains EOS token IDs", () => {
  assert.deepEqual(extractContinuation([1n, 2n, 101n, 102n, 248044n], [1n, 2n]), [101, 102, 248044]);
  assert.deepEqual(extractContinuation(new BigInt64Array([1n, 2n, 3n]), new BigInt64Array([1n, 2n])), [3]);
});

test("empty, truncated and prompt-free generation are not decoded as observations", () => {
  for (const sequence of [[], [1], [1, 2]]) assert.throws(() => extractContinuation(sequence, [1, 2]), { reasonCode: "qwen_generation_empty" });
  assert.throws(() => extractContinuation([101, 102, 103], [1, 2]), { reasonCode: "qwen_generation_prefix" });
});

test("unsafe or invalid token IDs fail the generation contract", () => {
  for (const token of [-1, NaN, 1.5, Number.MAX_SAFE_INTEGER + 1]) {
    assert.throws(() => extractContinuation([1, token], [1]), { reasonCode: "qwen_generation_prefix" });
  }
});

test("frozen profile supports only its recorded prompt, generation and resize", () => {
  assert.equal(profileMatches(structuredClone(PROFILE)), true);
  assert.equal(profileMatches({ ...PROFILE, prompt: "Read labels" }), false);
  assert.equal(profileMatches({ ...PROFILE, doSample: true }), false);
  assert.equal(profileMatches({ ...PROFILE, imageWidth: 672 }), false);
  assert.equal(profileMatches({ ...PROFILE, dtype: { ...PROFILE.dtype, vision_encoder: "q4" } }), false);
  assert.equal(Object.isFrozen(PROFILE), true);
  assert.equal(Object.isFrozen(PROFILE.dtype), true);
});

test("v2 conversation includes system string-enum rules and one user image turn", () => {
  const conversation = buildConversation(structuredClone(PROFILE));
  assert.equal(PROFILE.profileVersion, "qwen-web-v2");
  assert.deepEqual(conversation.map(turn => turn.role), ["system", "user"]);
  assert.equal(conversation[0].content, PROFILE.systemPrompt);
  assert.deepEqual(conversation[1].content, [{ type: "image" }, { type: "text", text: PROFILE.prompt }]);
  assert.match(conversation[0].content, /double-quoted string/);
  assert.match(conversation[0].content, /Do not use JSON booleans/);
  assert.match(conversation[1].content[1].text, /Never wrap the JSON in a code fence/);
  assert.equal(PROFILE.constrainedGeneration, false);
});

test("v1 or missing-system profiles cannot silently reuse the v2 chat", () => {
  assert.throws(() => buildConversation({ ...PROFILE, profileVersion: "qwen-web-v1" }), { reasonCode: "qwen_profile_mismatch" });
  const { systemPrompt: omitted, ...missingSystem } = PROFILE;
  assert.equal(typeof omitted, "string");
  assert.throws(() => buildConversation(missingSystem), { reasonCode: "qwen_profile_mismatch" });
});

test("import has no browser load side effect and unprepared analysis cannot produce success", async () => {
  const result = await analyze({ imageBlob: new Blob(["test"]), sampleId: "sample-test", profile: PROFILE });
  assert.equal(result.runStatus, "runtime_error");
  assert.equal(result.reasonCode, "qwen_not_prepared");
  assert.equal(result.observations, null);
  assert.equal(result.localRawText, null);
  assert.deepEqual(result.capabilities, Object.fromEntries(AXES.map(axis => [axis, true])));
  assert.deepEqual(await dispose(), { disposed: true, modelSessionCount: 0, physicalGpuMemoryMeasured: false });
});

test("download metadata must match all pinned selected files", () => {
  const metadata = { id: MODEL_ID, sha: MODEL_REVISION, private: false, gated: false,
    siblings: FILES.map(file => ({ rfilename: file.path, size: file.bytes, blobId: file.gitBlobId, lfs: file.sha256 ? { sha256: file.sha256 } : undefined })) };
  assert.equal(FILES.length, 13);
  assert.equal(FILES.reduce((sum,file) => sum + file.bytes,0), 871365677);
  assert.equal(validateMetadata(metadata), true);
  assert.throws(() => validateMetadata({ ...metadata, sha: "main" }), /identity differs/);
  const tampered = structuredClone(metadata);
  tampered.siblings[0].lfs.sha256 = "0".repeat(64);
  assert.throws(() => validateMetadata(tampered), /metadata differs/);
});

test("same-size tampered local model bytes fail integrity verification", async () => {
  const root = fileURLToPath(new URL("../../.local/vision-candidates-v1/qwen-implementation/", import.meta.url));
  await mkdir(root, { recursive: true });
  const temporary = await mkdtemp(join(root, "unit-integrity-"));
  try {
    const path = join(temporary, "weights.onnx");
    const data = Buffer.from("valid-model");
    const expected = { bytes: data.length, sha256: createHash("sha256").update(data).digest("hex") };
    await writeFile(path, data);
    assert.equal((await verifyFile(path, expected)).valid, true);
    await writeFile(path, Buffer.from("other-model"));
    assert.equal((await verifyFile(path, expected)).valid, false);
    assert.deepEqual(await verifyFile(join(temporary, "missing"), expected), { valid: false, missing: true });
    const textPath = join(temporary, "config.json");
    await writeFile(textPath, data);
    const gitBlobId = createHash("sha1").update(`blob ${data.length}\0`).update(data).digest("hex");
    assert.equal((await verifyFile(textPath, { bytes: data.length, gitBlobId })).valid, true);
    assert.equal((await readFile(path)).length, data.length);
  } finally { await rm(temporary, { recursive: true }); }
});
