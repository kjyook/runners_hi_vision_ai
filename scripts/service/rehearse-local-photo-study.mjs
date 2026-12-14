import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdir, readFile, readdir, realpath, writeFile, copyFile } from "node:fs/promises";
import { dirname, isAbsolute, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";
import { spawn } from "node:child_process";

const root = fileURLToPath(new URL("../../", import.meta.url));
const manifestHash = "ca83c89cb554a8d6fd22621dc22b462a576f4fa40a7ba4b4cdc6300b60d424fc";
const modelHash = "f324569ed7981995c6bb3b937f8dd23223af949de2f04a690c2cd64d6d276b3c";
const cameraSources = [
  ["v15-test-01-02.png", "922e118aa9f90fd92e2f1738f586fcad3b787c6e30ec854f77666df3200e6290"],
  ["v15-test-01-05.png", "f2e05ecc47eca7ad6af9c011a57e682192ba4431ed9c5aedf43484dea8935587"],
];
export const sha256 = bytes => createHash("sha256").update(bytes).digest("hex");

async function stageFile(source, target, expectedHash, expectedBytes) {
  const bytes = await readFile(source);
  assert.equal(sha256(bytes), expectedHash, `Asset digest mismatch at ${source}`);
  if (expectedBytes !== undefined) assert.equal(bytes.length, expectedBytes);
  await mkdir(dirname(target), { recursive: true });
  await writeFile(target, bytes);
}

async function snapshotOwnedNames(folder) {
  const entries = await readdir(folder, { withFileTypes: true });
  const photos = entries.filter(entry => entry.isFile() && /^rhv-[a-f0-9]{64}\.jpg$/.test(entry.name));
  return Object.fromEntries(await Promise.all(photos.map(async ({ name }) => [
    name, sha256(await readFile(resolve(folder, name))),
  ])));
}

function run(command, args, cwd, env) {
  return new Promise((done, reject) => {
    const child = spawn(command, args, { cwd, env, stdio: "inherit" });
    child.once("error", reject);
    child.once("close", (code, signal) => code === 0 ? done() : reject(new Error(`${command} failed: ${code ?? signal}`)));
  });
}

async function main() {
  const { values } = parseArgs({ options: {
    "assets-root": { type: "string" }, output: { type: "string" }, folder: { type: "string" },
  } });
  for (const name of ["assets-root", "output", "folder"]) {
    assert.ok(values[name] && isAbsolute(values[name]), `Specify --${name} as an absolute path`);
  }
  for (const key of ["JAVA_HOME", "RHV_CHROME_NODE", "RHV_PLAYWRIGHT_MODULE", "RHV_CHROME_PATH"]) {
    assert.ok(process.env[key], `Set ${key}`);
  }
  const output = resolve(values.output), approvedFolder = await realpath(values.folder);
  const privateRoot = resolve(root, ".local");
  const rel = relative(privateRoot, output);
  assert.ok(rel && !rel.startsWith("..") && !isAbsolute(rel), "Place output under this checkout's ignored .local");
  await mkdir(dirname(output), { recursive: true });
  await mkdir(output);
  const publicRoot = resolve(output, "public");
  const manifestPath = resolve(values["assets-root"], ".local/a-runtime-smoke-20261107/source/frontend/public/study-models", manifestHash + "-manifest.json");
  const manifestBytes = await readFile(manifestPath);
  assert.equal(sha256(manifestBytes), manifestHash);
  const manifest = JSON.parse(manifestBytes);
  assert.equal(manifest.behavior.modelArtifactSha256, modelHash);
  assert.equal(manifest.researchOnly, true);
  assert.equal(manifest.provider, "wasm");
  for (const asset of Object.values(manifest.assets)) {
    assert.match(asset.url, /^\/study-models\/[a-zA-Z0-9._-]+$/);
    const filename = asset.url.split("/").at(-1);
    await stageFile(resolve(dirname(manifestPath), filename), resolve(publicRoot, "study-models", filename), asset.sha256, asset.byteLength);
  }
  const manifestUrl = "/study-models/" + manifestHash + "-manifest.json";
  await copyFile(manifestPath, resolve(publicRoot, manifestUrl.slice(1)));
  const images = [];
  for (const [filename, hash] of cameraSources) {
    const url = "/rehearsal-input/" + filename;
    await stageFile(resolve(values["assets-root"], ".local/vision-classifiers-v15/dataset/samples", filename), resolve(publicRoot, url.slice(1)), hash);
    images.push({ url, sha256: hash });
  }
  const folderBefore = await snapshotOwnedNames(approvedFolder);
  await writeFile(resolve(output, "fixture-input.json"), JSON.stringify({
    model: manifest.behavior, images, publicRoot, manifestUrl, manifestSha256: manifestHash, approvedFolder,
  }, null, 2));
  const env = { ...process.env, RHV_LOCAL_PHOTO_REHEARSAL: "1", RHV_LOCAL_PHOTO_REHEARSAL_OUTPUT: output };
  let junitCopied = false;
  try {
    await run("pnpm", ["--filter", "@runners-high/contracts", "build"], root, env);
    await run("./gradlew", ["--offline", "test", "--rerun", "--tests", "*LocalPhotoStudyRehearsalMysqlTest"], resolve(root, "backend"), env);
  } finally {
    const junit = resolve(root, "backend/build/test-results/test/TEST-com.runnershigh.service.observations.LocalPhotoStudyRehearsalMysqlTest.xml");
    await copyFile(junit, resolve(output, "junit.xml")).then(() => { junitCopied = true; }, error => { if (error.code !== "ENOENT") throw error; });
    const folderAfter = await snapshotOwnedNames(approvedFolder);
    for (const [name, hash] of Object.entries(folderBefore)) assert.equal(folderAfter[name], hash, `Existing photo changed: ${name}`);
    const remaining = Object.keys(folderAfter).filter(name => !Object.hasOwn(folderBefore, name));
    await writeFile(resolve(output, "folder-result.json"), JSON.stringify({ preservedExisting: Object.keys(folderBefore).length, remaining, junitCopied }, null, 2));
  }
  const browserResult = JSON.parse(await readFile(resolve(output, "browser-result.json"), "utf8"));
  assert.equal(browserResult.status, "pass");
  assert.ok(junitCopied, "The opt-in test must actually run");
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
}
