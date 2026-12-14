import { Buffer } from "node:buffer";
import { constants } from "node:fs";
import fs from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createHash, randomUUID } from "node:crypto";
import { behaviorV15AssetPins, behaviorV15Model, behaviorV15PolicyJson } from "../../frontend/src/capture/behavior-v15-policy.ts";
import { deskMarginModel, decisionPolicyJson } from "../../frontend/src/capture/desk-resting-policy.ts";
import { validateStudentModelManifest } from "../../frontend/src/capture/model-manifest.ts";

const workspaceRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const assetSources = Object.freeze({
  model: ".local/vision-classifiers-v15/training/run1/v15-selected.onnx",
  runtimeModule: ".local/vision-candidates-v1/runtime/ort/ort.webgpu.bundle.min.mjs",
  runtimeLoader: ".local/vision-candidates-v1/runtime/ort/ort-wasm-simd-threaded.asyncify.mjs",
  runtimeWasm: ".local/vision-candidates-v1/runtime/ort/ort-wasm-simd-threaded.asyncify.wasm",
});
const labels = Object.freeze({ model: "v15-selected.onnx", runtimeModule: "ort.webgpu.bundle.min.mjs",
  runtimeLoader: "ort-wasm-simd-threaded.asyncify.mjs", runtimeWasm: "ort-wasm-simd-threaded.asyncify.wasm" });
const limitKeys = Object.freeze(["maxImageBytes", "maxImagePixels", "prepareTimeoutMs", "inferenceTimeoutMs"]);
const digest = value => createHash("sha256").update(value).digest("hex");
const failure = code => { throw new Error(code); };
const exact = (value, names) => !!value && Object.getPrototypeOf(value) === Object.prototype
  && Reflect.ownKeys(value).length === names.length && names.every(name => {
    const item = Object.getOwnPropertyDescriptor(value, name); return item?.enumerable && Object.hasOwn(item, "value");
  });
const safePath = value => typeof value === "string" && path.isAbsolute(value) && [...value].every(character => character.charCodeAt(0) >= 32 && character.charCodeAt(0) !== 127);
const safeVersion = value => typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value) && !/[^A-Za-z0-9._:-]/.test(value);

/** Deliberately no policy defaults for image budgets or time limits. */
export function parseStudentModelAssetArgs(argv) {
  try {
    if (!Array.isArray(argv) || argv.length % 2 !== 0) failure("invalid_asset_arguments");
    const names = { "--source-root": "sourceRoot", "--output": "output", "--manifest-version": "manifestVersion", "--decision-policy": "decisionPolicy",
      "--max-image-bytes": "maxImageBytes", "--max-image-pixels": "maxImagePixels",
      "--prepare-timeout-ms": "prepareTimeoutMs", "--inference-timeout-ms": "inferenceTimeoutMs" };
    const values = {};
    for (let i = 0; i < argv.length; i += 2) {
      if (typeof argv[i] !== "string" || !Object.hasOwn(names, argv[i])) failure("invalid_asset_arguments");
      const key = names[argv[i]], value = argv[i + 1];
      if (!key || Object.hasOwn(values, key) || typeof value !== "string" || !value || value.startsWith("--")) failure("invalid_asset_arguments");
      values[key] = value;
    }
    if (!safePath(values.sourceRoot) || !safePath(values.output)) failure("invalid_asset_arguments");
    const limits = {};
    for (const key of limitKeys) {
      if (typeof values[key] !== "string" || !/^[1-9][0-9]*$/.test(values[key])) failure("invalid_asset_arguments");
      const value = Number(values[key]);
      if (!Number.isSafeInteger(value) || (key.endsWith("TimeoutMs") && value > 2147483647)) failure("invalid_asset_arguments");
      limits[key] = value;
    }
    const manifestVersion = values.manifestVersion ?? "behavior-v15-local-research-v1";
    if (values.decisionPolicy !== undefined && values.decisionPolicy !== "desk-margin-v2") failure("invalid_asset_arguments");
    if (!safeVersion(manifestVersion)) failure("invalid_asset_arguments");
    return Object.freeze({ sourceRoot: path.resolve(values.sourceRoot), output: path.resolve(values.output),
      ...(values.decisionPolicy ? {decisionPolicy: values.decisionPolicy} : {}), manifestVersion, limits: Object.freeze(limits) });
  } catch { failure("invalid_asset_arguments"); }
}

async function assertDirectoryChain(directory, allowMissing = false) {
  const absolute = path.resolve(directory), parsed = path.parse(absolute);
  let current = parsed.root;
  for (const part of absolute.slice(parsed.root.length).split(path.sep).filter(Boolean)) {
    current = path.join(current, part);
    let stat;
    try { stat = await fs.lstat(current); }
    catch (error) { if (allowMissing && error.code === "ENOENT") return; throw error; }
    if (stat.isSymbolicLink() || !stat.isDirectory()) failure("unsafe_asset_directory");
  }
}
async function safeRead(file, pin = null) {
  await assertDirectoryChain(path.dirname(file));
  let handle;
  try {
    handle = await fs.open(file, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0));
    const before = await handle.stat();
    if (!before.isFile() || (pin && before.size !== pin.byteLength)) failure("invalid_asset_source");
    const value = await handle.readFile();
    const after = await handle.stat();
    if (!after.isFile() || before.size !== after.size || before.mtimeMs !== after.mtimeMs || value.byteLength !== before.size
      || (pin && digest(value) !== pin.sha256)) failure("invalid_asset_source");
    return value;
  } finally { await handle?.close(); }
}
async function syncDirectory(directory) {
  const handle = await fs.open(directory, constants.O_RDONLY);
  try { await handle.sync(); } finally { await handle.close(); }
}

/**
 * Creates only a verified content-addressed file. This helper never overwrites a differing entry.
 * Directory ownership is checked around operations; external native directory renames cannot be
 * made atomic with all Node filesystem calls, so this is not an adversarial filesystem transaction.
 */
export async function installVerifiedModelFile(directory, name, bytes, expectedSha256) {
  if (!safePath(directory) || !/^[a-f0-9]{64}$/.test(expectedSha256) || !Buffer.isBuffer(bytes)
    || typeof name !== "string"
    || !/^[a-f0-9]{64}-[A-Za-z0-9._-]+$/.test(name) || !name.startsWith(expectedSha256 + "-")) failure("invalid_asset_install");
  const content = Buffer.from(bytes);
  if (digest(content) !== expectedSha256) failure("invalid_asset_install");
  await assertDirectoryChain(directory);
  const target = path.join(directory, name), pin = { sha256: expectedSha256, byteLength: content.byteLength };
  try {
    const existing = await fs.lstat(target);
    if (!existing.isFile() || existing.isSymbolicLink()) failure("asset_output_conflict");
    await safeRead(target, pin); return "reused";
  } catch (error) { if (error.code !== "ENOENT") failure("asset_output_conflict"); }
  const temporary = path.join(directory, `.asset-${randomUUID()}.tmp`);
  let handle;
  try {
    handle = await fs.open(temporary, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | (constants.O_NOFOLLOW ?? 0), 0o600);
    await handle.writeFile(content); await handle.sync(); await handle.close(); handle = null;
    await assertDirectoryChain(directory);
    try { await fs.link(temporary, target); }
    catch (error) { if (error.code !== "EEXIST") throw error; await safeRead(target, pin); return "reused"; }
    await syncDirectory(directory);
    await safeRead(target, pin);
    return "installed";
  } catch { failure("asset_output_conflict"); }
  finally { await handle?.close(); await fs.unlink(temporary).catch(error => { if (error.code !== "ENOENT") throw new Error("asset_output_conflict"); }); }
}

/** Offline local packaging only. Does not start a server or change runtime environment/registry. */
export async function prepareStudentModelAssets(options, context = {}) {
  try {
    const names = ["sourceRoot", "output", "manifestVersion", "limits"];
    const useMargin = Object.hasOwn(options ?? {}, "decisionPolicy");
    if (useMargin) names.push("decisionPolicy");
    if (!exact(options, names) || (useMargin && options.decisionPolicy !== "desk-margin-v2") || !safePath(options.sourceRoot) || !safePath(options.output) || !safeVersion(options.manifestVersion)
      || !exact(options.limits, limitKeys) || !limitKeys.every(key => Number.isSafeInteger(options.limits[key]) && options.limits[key] > 0)
      || options.limits.prepareTimeoutMs > 2147483647 || options.limits.inferenceTimeoutMs > 2147483647) failure("invalid_asset_arguments");
    if (!exact(context, Object.hasOwn(context, "workspaceRoot") ? ["workspaceRoot"] : [])) failure("invalid_asset_arguments");
    const root = path.resolve(context.workspaceRoot ?? workspaceRoot), sourceRoot = path.resolve(options.sourceRoot), output = path.resolve(options.output);
    const manifestVersion = options.manifestVersion, limits = Object.freeze({ ...options.limits });
    if (!safePath(root) || output !== path.join(root, "frontend/public/study-models")) failure("unsafe_asset_output");
    await assertDirectoryChain(root); await assertDirectoryChain(sourceRoot); await assertDirectoryChain(output, true);
    if (digest(Buffer.from(behaviorV15PolicyJson, "utf8")) !== behaviorV15Model.decisionPolicyHash) failure("invalid_asset_policy");
    const behavior = useMargin ? deskMarginModel : behaviorV15Model;
    if (useMargin && digest(Buffer.from(decisionPolicyJson(behavior.decisionPolicyHash))) !== behavior.decisionPolicyHash) failure("invalid_asset_policy");
    const policy = JSON.parse(behaviorV15PolicyJson);
    if (policy.schemaVersion !== 1 || policy.modelId !== behaviorV15Model.modelId || Object.keys(policy.sources).length !== 7) failure("invalid_asset_policy");
    for (const [relative, sha256] of Object.entries(policy.sources)) {
      if (!/^experiments\/web-vision-classifiers-v[0-9]+\/web\/(common|decisions)\.mjs$/.test(relative)) failure("invalid_asset_policy");
      const original = await safeRead(path.join(sourceRoot, relative));
      if (digest(original) !== sha256) failure("invalid_asset_policy");
      const vendor = path.join(root, "frontend/src/capture/model-vendor", relative.slice("experiments/".length));
      try {
        const vendorBytes = await safeRead(vendor);
        if (digest(vendorBytes) !== sha256) failure("invalid_asset_policy");
      } catch (error) { if (error.code !== "ENOENT") throw error; }
    }
    const buffers = {}, assets = {};
    for (const key of Object.keys(assetSources)) {
      const pin = behaviorV15AssetPins[key];
      buffers[key] = await safeRead(path.join(sourceRoot, assetSources[key]), pin);
      assets[key] = { url: `/study-models/${pin.sha256}-${labels[key]}`, ...pin };
    }
    const manifest = validateStudentModelManifest({ schemaVersion: 1, manifestVersion,
      researchOnly: true, behavior, provider: "wasm", assets, limits,
      focus: { status: "unavailable", reason: "model_unavailable" } });
    const manifestBytes = Buffer.from(JSON.stringify(manifest, null, 2) + "\n", "utf8");
    const manifestSha256 = digest(manifestBytes), manifestName = `${manifestSha256}-manifest.json`;
    await fs.mkdir(output, { recursive: true, mode: 0o700 }); await assertDirectoryChain(output);
    const installed = {};
    for (const key of Object.keys(assetSources)) installed[key] = await installVerifiedModelFile(output,
      path.basename(assets[key].url), buffers[key], assets[key].sha256);
    // Publication point: every referenced asset was durably installed and reread before this name exists.
    installed.manifest = await installVerifiedModelFile(output, manifestName, manifestBytes, manifestSha256);
    return Object.freeze({ status: "packaged", researchOnly: true, manifestUrl: `/study-models/${manifestName}`,
      manifestSha256, manifest, installed: Object.freeze(installed) });
  } catch (error) {
    const allowed = ["invalid_asset_arguments", "unsafe_asset_output", "unsafe_asset_directory", "invalid_asset_policy", "invalid_asset_source", "asset_output_conflict"];
    let code = "asset_packaging_failed";
    try { if (allowed.includes(error?.message)) code = error.message; } catch { /* No private accessor details. */ }
    failure(code);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const result = await prepareStudentModelAssets(parseStudentModelAssetArgs(process.argv.slice(2)));
    process.stdout.write(JSON.stringify({ status: result.status, researchOnly: result.researchOnly,
      manifestUrl: result.manifestUrl, manifestSha256: result.manifestSha256, installed: result.installed }) + "\n");
  } catch (error) { process.stderr.write((error.message ?? "asset_packaging_failed") + "\n"); process.exitCode = 1; }
}
