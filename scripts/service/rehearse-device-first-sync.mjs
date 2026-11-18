import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createWriteStream, createReadStream } from "node:fs";
import { mkdir, readFile, writeFile, readdir, stat, copyFile } from "node:fs/promises";
import { resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { spawn } from "node:child_process";

// Opt-in development experiment. It runs the default App; assets/results stay outside Git.
const { Buffer } = globalThis;
const approvedFolder = "/Users/kjyook/coding/runners_hi_vision_ai/.local/student-study-capture-2026-11-03/browser/test-folder";
const owned = ["scripts/service/rehearse-device-first-sync.mjs", "backend/src/test/java/com/runnershigh/service/observations/DeviceFirstStudyRehearsalMysqlTest.java", "backend/src/test/browser/device-first-study-rehearsal-chrome.mjs"];
const digest = bytes => createHash("sha256").update(bytes).digest("hex");
export function parseArgs(argv) {
  const values = {};
  for (let i = 0; i < argv.length; i += 2) {
    const name = argv[i];
    assert.ok(["--source", "--base-sha", "--assets-root", "--output", "--case"].includes(name) && !Object.hasOwn(values, name) && argv[i + 1], "invalid_rehearsal_arguments");
    values[name] = argv[i + 1];
  }
  assert.match(values["--base-sha"] ?? "", /^[a-f0-9]{40}$/);
  assert.ok(["smoke", "full"].includes(values["--case"] ?? "smoke"));
  for (const key of ["--source", "--assets-root", "--output"]) assert.ok(values[key]?.startsWith("/"), "absolute_paths_required");
  return { source: resolve(values["--source"]), base: values["--base-sha"], assets: resolve(values["--assets-root"]), output: resolve(values["--output"]), mode: values["--case"] ?? "smoke" };
}
async function command(argv, cwd, env, output) {
  const started = Date.now(), child = spawn(argv[0], argv.slice(1), { cwd, env, stdio: ["ignore", "pipe", "pipe"] });
  const log = createWriteStream(output + ".log", { flags: "wx" });
  child.stdout.on("data", value => { log.write(value); process.stdout.write(value); });
  child.stderr.on("data", value => { log.write(value); process.stderr.write(value); });
  const code = await new Promise((done, reject) => { child.on("error", reject); child.on("close", done); });
  await new Promise((done, reject) => { log.on("error", reject); log.end(done); });
  await writeFile(output + ".command.json", JSON.stringify({ argv, cwd, pid: child.pid, exitCode: code, elapsedMs: Date.now() - started }, null, 2));
  assert.equal(code, 0, `command_failed_see_${output}.log`);
}
async function capture(argv, cwd) {
  const child = spawn(argv[0], argv.slice(1), { cwd, stdio: ["ignore", "pipe", "pipe"] });
  const parts = [], errors = [];
  child.stdout.on("data", value => parts.push(value)); child.stderr.on("data", value => errors.push(value));
  const code = await new Promise((done, reject) => { child.on("error", reject); child.on("close", done); });
  assert.equal(code, 0, Buffer.concat(errors).toString()); return Buffer.concat(parts).toString();
}
async function folderSnapshot() {
  const result = {};
  for (const name of await readdir(approvedFolder)) {
    const path = resolve(approvedFolder, name), info = await stat(path);
    if (info.isFile()) result[name] = { bytes: info.size, sha256: digest(await readFile(path)) };
  }
  return result;
}
export async function run(args) {
  assert.ok(args.output.startsWith(resolve(args.source,".local")+"/")||args.output.startsWith("/private/tmp/"),"output_must_be_private");
  await mkdir(dirname(args.output),{recursive:true});
  await mkdir(args.output); // A fresh directory is mandatory; preserve every failed attempt.
  const state = { status: "running", mode: args.mode, source: args.source, callerDeclaredBase: args.base, startedAt: new Date().toISOString(), limitations: ["Synthetic PNG-backed MediaStream; actual camera JPEG and A/WASM, no physical camera or accuracy approval", "Explicit1h lab lease/stream/profile; not default10m uninterrupted operation", "full mode alone requests the real16–17min experiment; smoke cannot claim its acceptance"] };
  const save = async () => writeFile(resolve(args.output, "runner-result.json"), JSON.stringify(state, null, 2));
  await save();
  try {
    state.head = (await capture(["git", "rev-parse", "HEAD"], args.source)).trim();
    await capture(["git", "merge-base", "--is-ancestor", args.base, "HEAD"], args.source);
    const files = [...new Set((await capture(["git", "ls-files", "-z"], args.source)).split("\0").filter(Boolean).concat(owned))];
    const fingerprints = {};
    for (const file of files) fingerprints[file] = digest(await readFile(resolve(args.source, file)));
    await writeFile(resolve(args.output, "source-sha256.json"), JSON.stringify(fingerprints, null, 2));
    for (const file of owned) { const dest=resolve(args.output,"source-files",file);await mkdir(dirname(dest),{recursive:true});await copyFile(resolve(args.source,file),dest); }
    await writeFile(resolve(args.output, "source-status.txt"), await capture(["git", "status", "--short"], args.source));
    const research = JSON.parse(await readFile(resolve(args.assets, ".local/preflight-device-first-rehearsal/research.json"), "utf8"));
    const manifestPath = resolve(args.assets, research.actualA.manifest), manifestBytes = await readFile(manifestPath), manifest = JSON.parse(manifestBytes);
    assert.equal(manifest.researchOnly, true); assert.equal(manifest.provider, "wasm");
    assert.equal(manifest.behavior.modelArtifactSha256, research.actualA.artifactHash);
    const publicRoot = resolve(args.output, "public"); await mkdir(publicRoot);
    const pins = {};
    for (const asset of Object.values(manifest.assets)) {
      assert.match(asset.url, /^\/study-models\/[a-zA-Z0-9._-]+$/);
      const bytes = await readFile(resolve(dirname(manifestPath), asset.url.split("/").at(-1)));
      assert.equal(bytes.length, asset.byteLength); assert.equal(digest(bytes), asset.sha256);
      const dest = resolve(publicRoot, asset.url.slice(1)); await mkdir(dirname(dest), { recursive: true }); await writeFile(dest, bytes);
      pins[asset.url] = { bytes: bytes.length, sha256: asset.sha256 };
    }
    const manifestUrl = "/study-models/" + manifestPath.split("/").at(-1); await copyFile(manifestPath, resolve(publicRoot, manifestUrl.slice(1)));
    const imageNames = [...research.actualA.phonePositive.slice(0, 2), research.actualA.readingPositive, research.actualA.restingPositive, research.actualA.allUnknownSuccess];
    const images = [];
    for (const name of imageNames) {
      assert.match(name, /^[a-zA-Z0-9._-]+\.png$/);
      const bytes = await readFile(resolve(args.assets, research.actualA.imageRoot, name)), url = "/rehearsal-input/" + name;
      await mkdir(dirname(resolve(publicRoot, url.slice(1))), { recursive: true }); await writeFile(resolve(publicRoot, url.slice(1)), bytes);
      images.push({ name, url, sha256: digest(bytes) });
    }
    await writeFile(resolve(args.output, "fixture-input.json"), JSON.stringify({ schemaVersion: 1, mode: args.mode, manifestUrl, manifestSha256: digest(manifestBytes), model: manifest.behavior, publicRoot, approvedFolder, images, assets: pins }, null, 2));
    const before = await folderSnapshot(); await writeFile(resolve(args.output, "folder-before.json"), JSON.stringify(before, null, 2));
    const env = { ...process.env, RHV_DEVICE_FIRST_REHEARSAL: "1", RHV_DEVICE_FIRST_REHEARSAL_OUTPUT: args.output };
    assert.ok(env.JAVA_HOME && env.RHV_CHROME_NODE && env.RHV_PLAYWRIGHT_MODULE && env.RHV_CHROME_PATH, "explicit_java_node_chrome_environment_required");
    const browserHash=createHash("sha256");for await(const chunk of createReadStream(env.RHV_CHROME_PATH))browserHash.update(chunk);
    state.runtime={node:process.version,javaHome:env.JAVA_HOME,chromeExecutable:env.RHV_CHROME_PATH,chromeExecutableSha256:browserHash.digest("hex"),playwrightModule:env.RHV_PLAYWRIGHT_MODULE};
    try{const metadata=JSON.parse(await readFile(resolve(args.assets,".local/wi07-tooling/browser.json"),"utf8"));if(metadata.executablePath===env.RHV_CHROME_PATH)state.runtime.browserDistribution=metadata;}catch(error){if(error.code!=="ENOENT")throw error;}
    await save();
    await command(["pnpm", "--filter", "@runners-high/contracts", "build"], args.source, env, resolve(args.output, "contracts"));
    try {
      await command(["./gradlew", "--offline", "--no-daemon", "test", "--tests", "*DeviceFirstStudyRehearsalMysqlTest"], resolve(args.source, "backend"), env, resolve(args.output, "gradle"));
    } finally {
      const xml = resolve(args.source, "backend/build/test-results/test/TEST-com.runnershigh.service.observations.DeviceFirstStudyRehearsalMysqlTest.xml");
      try { await copyFile(xml, resolve(args.output, "junit.xml")); } catch (error) { if (error.code !== "ENOENT") state.xmlCopyError = error.message; }
      const after = await folderSnapshot(); await writeFile(resolve(args.output, "folder-after.json"), JSON.stringify(after, null, 2));
      for (const [name, info] of Object.entries(before)) assert.deepEqual(after[name], info, `preexisting_folder_file_changed:${name}`);
      state.newFilesRemaining = Object.keys(after).filter(name => !Object.hasOwn(before, name));
      state.preexistingFolderPreserved = true;
    }
    state.status = "pass";
  } catch (error) { state.status = "failed"; state.error = error.message; throw error; }
  finally { state.finishedAt = new Date().toISOString(); await save(); }
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  run(parseArgs(process.argv.slice(2))).catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
}
