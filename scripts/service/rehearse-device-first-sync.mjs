import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createWriteStream, createReadStream } from "node:fs";
import { mkdir, readFile, writeFile, readdir, stat, copyFile } from "node:fs/promises";
import { resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { spawn } from "node:child_process";

// Opt-in development experiment. It runs the default App; assets/results stay outside Git.
const { Buffer } = globalThis;
const rehearsalAssets=Object.freeze({
  manifest:".local/a-runtime-smoke-20261107/source/frontend/public/study-models/ca83c89cb554a8d6fd22621dc22b462a576f4fa40a7ba4b4cdc6300b60d424fc-manifest.json",
  manifestSha256:"ca83c89cb554a8d6fd22621dc22b462a576f4fa40a7ba4b4cdc6300b60d424fc",
  artifactHash:"f324569ed7981995c6bb3b937f8dd23223af949de2f04a690c2cd64d6d276b3c",
  imageRoot:".local/vision-classifiers-v15/dataset/samples",
  images:[{"name":"v15-test-01-05.png","sha256":"f2e05ecc47eca7ad6af9c011a57e682192ba4431ed9c5aedf43484dea8935587"},{"name":"v15-test-02-02.png","sha256":"40bf0c6496d31ea8004e8525c0509120cec1aac4d224bcf566734112671fba54"},{"name":"v15-test-01-02.png","sha256":"922e118aa9f90fd92e2f1738f586fcad3b787c6e30ec854f77666df3200e6290"},{"name":"v15-test-01-12.png","sha256":"3083ac213cd302dcdb8835dc3943fd32f8ab1690579a51270e77d5b5adcd7ac4"},{"name":"v15-test-01-01.png","sha256":"6d02d759c0ac0dd9a43aed8e11a65a33eb8d582bd8836d51018f2b83a2260676"},{"name":"v15-test-02-13.png","sha256":"eeb7c1130164c7ec55630594c99e61802e1dc6830e8bf24c5246c715c067d01c"}] });
const owned = ["scripts/service/rehearse-device-first-sync.mjs", "backend/src/test/java/com/runnershigh/service/observations/DeviceFirstStudyRehearsalMysqlTest.java", "backend/src/test/browser/device-first-study-rehearsal-chrome.mjs"];
const digest = bytes => createHash("sha256").update(bytes).digest("hex");

/** Read-only projection of native IDB documents. Mutable queue rows intentionally contain no ACKs.
 * Join only the exact owner's separate durable archives; retain the untouched raw documents as proof. */
export function materializeIntervalOutbox(snapshot, contract) {
  const ownerFields = ["accountId", "facilityId", "studentId", "deviceId"];
  const documentFields = ["key", "ownerKey", "owner", "namespace", "id", "revision", "value", "firstSavedAt", "expiresAt"];
  const entryFields = ["submission", "bodyHash", "batchContentHash", "recentContentHash", "state", "attempts", "deliveryExpiresAt", "nextAttemptAt", "leaseToken", "leaseUntil", "batchReceipt", "recentReceipt", "lastError"];
  const exact = (value, fields) => {
    assert.ok(value && typeof value === "object" && !Array.isArray(value), "native_snapshot_record_required");
    assert.deepEqual(Object.keys(value).sort(), [...fields].sort(), "native_snapshot_exact_fields_required");
  };
  const document = (row, namespace, owner = row.owner) => {
    exact(row, documentFields); exact(row.owner, ownerFields);
    assert.ok(ownerFields.every(key => contract.isServiceId(row.owner[key])), "native_document_owner_required");
    assert.deepEqual(row.owner, owner, "native_ACK_owner_mismatch");
    assert.equal(row.namespace, namespace);
    assert.ok(contract.isServiceId(row.id));
    assert.equal(row.ownerKey, JSON.stringify(ownerFields.map(key => row.owner[key])));
    assert.equal(row.key, JSON.stringify([row.ownerKey, namespace + "/" + row.id]));
    assert.ok(Number.isSafeInteger(row.revision) && row.revision > 0);
    assert.ok(Number.isSafeInteger(row.firstSavedAt) && row.firstSavedAt >= 0 && Number.isSafeInteger(row.expiresAt) && row.expiresAt > row.firstSavedAt);
    return row;
  };
  const result = [];
  for (const [name, stores] of Object.entries(snapshot)) {
    if (!name.startsWith("rhv-study-details-v1-")) continue;
    assert.ok(Array.isArray(stores.documents), "native_documents_store_required");
    const rawRows = stores.documents.filter(row => row.namespace === "interval-outbox");
    for (const raw of rawRows) {
      document(raw, "interval-outbox");
      const entry = raw.value; exact(entry, entryFields);
      const checked = contract.validateStudyIntervalSyncSubmission(entry.submission);
      assert.ok(checked.ok, "native_outbox_submission_invalid");
      const { batch, recentState } = checked.value;
      assert.equal(raw.id, batch.batchId);
      for (const key of ["facilityId", "studentId", "deviceId"]) assert.equal(raw.owner[key], batch.scope[key], "native_outbox_scope_mismatch");
      assert.equal(entry.bodyHash, digest(contract.canonicalStudyInterval(entry.submission)));
      assert.equal(entry.batchContentHash, digest(contract.canonicalStudyInterval(batch)));
      assert.equal(entry.recentContentHash, recentState === null ? null : digest(contract.canonicalStudyInterval(recentState)));
      assert.ok(["queued", "sending", "acknowledged", "failed", "expired"].includes(entry.state));
      assert.ok(Number.isSafeInteger(entry.attempts) && entry.attempts >= 0 && Number.isSafeInteger(entry.nextAttemptAt));
      assert.ok(Number.isSafeInteger(entry.deliveryExpiresAt) && entry.deliveryExpiresAt > raw.firstSavedAt && entry.deliveryExpiresAt <= raw.expiresAt);
      assert.ok(entry.state === "sending" ? contract.isServiceId(entry.leaseToken) && Number.isSafeInteger(entry.leaseUntil) : entry.leaseToken === null && entry.leaseUntil === null);
      assert.ok(entry.lastError === null || typeof entry.lastError === "string");
      assert.equal(entry.batchReceipt, null, "raw_queue_must_not_supply_an_ACK");
      assert.equal(entry.recentReceipt, null, "raw_queue_must_not_supply_an_ACK");
      const archive = (namespace, id) => {
        const matches = stores.documents.filter(row => row.namespace === namespace && row.id === id);
        assert.ok(matches.length <= 1, "ambiguous_native_ACK_archive");
        return matches.length ? document(matches[0], namespace, raw.owner) : null;
      };
      const batchArchive = archive("interval-batch-acks", batch.batchId);
      const recentArchive = recentState === null ? null : archive("interval-recent-acks", recentState.snapshotId);
      if (batchArchive) {
        const ack = { status: "accepted", receipt: batchArchive.value };
        assert.ok(contract.validateStudyIntervalResult(ack).ok && contract.studyIntervalReceiptMatches(batch, ack, entry.batchContentHash), "native_batch_ACK_binding_invalid");
      }
      if (recentArchive) {
        const ack = { status: "accepted", receipt: recentArchive.value };
        assert.ok(contract.validateStudyRecentStateResult(ack).ok && recentArchive.value.snapshotId === recentState.snapshotId && recentArchive.value.contentHash === entry.recentContentHash, "native_recent_ACK_binding_invalid");
      }
      // Missing archives remain missing, even when the raw queue says acknowledged. Never infer a receipt.
      result.push({ ...raw, value: { ...entry, batchReceipt: batchArchive?.value ?? null, recentReceipt: recentArchive?.value ?? null }, rawDocument: raw,
        receiptDocuments: { batch: batchArchive, recent: recentArchive } });
    }
  }
  return result;
}

/** Whole-flow success requires both independent ACKs when this frozen submission includes recent state. */
export function hasCompleteIntervalAck(row, contract) {
  const entry = row?.value;
  if (!entry || entry.state !== "acknowledged" || !entry.batchReceipt || !entry.submission) return false;
  const recent = entry.submission.recentState;
  if (recent === null ? entry.recentReceipt !== null : !entry.recentReceipt) return false;
  return contract.studyIntervalSyncResultMatches(entry.submission, { schemaVersion: 1,
    batch: { status: "accepted", receipt: entry.batchReceipt },
    recentState: recent === null ? { status: "not_provided" } : { status: "accepted", receipt: entry.recentReceipt },
  }, { batchContentHash: entry.batchContentHash, recentContentHash: entry.recentContentHash });
}

/** Execution witnesses, not model-accuracy or operating-quality approval. Kept pure for negative tests. */
export function assertActualAnalysis(row, model, contract) {
  assert.ok(row?.analysis && contract.validateObservationEnvelope(row.analysis).ok, "valid_actual_analysis_required");
  const submission = row.analysis.submission;
  assert.equal(submission.captureId, row.capture.captureId);
  assert.equal(submission.inferenceStatus, "success", "actual_A_inference_must_succeed");
  assert.equal(submission.failureReason, null);
  assert.deepEqual(submission.model, model); assert.deepEqual(row.expectedModel, model);
  assert.ok(contract.isFiveFactorObservation(submission.factors), "actual_five_factors_required");
  assert.equal(submission.focus.status, "not_run"); assert.equal(submission.focus.reason, "model_unavailable");
  for (const key of ["model", "labelSchemaVersion", "calibrationVersion", "studyVisualSupport", "rawScore", "calibratedScore", "knownProbability", "headDirection", "gazeDirection", "visibility"]) assert.equal(submission.focus[key], null, "B_and_service_focus_must_remain_unavailable");
  return submission;
}
export function assertClosedQuarter(row, details, model, contract) {
  const batch = row.value.submission.batch, left = Date.parse(batch.window.start), right = Date.parse(batch.window.end);
  assert.equal(right - left, 900000); assert.equal((left - Date.parse(batch.period.start)) % 900000, 0);
  assert.equal(batch.policy.cadenceMs, 20000); assert.deepEqual(batch.policy.model, model);
  const scope = batch.scope, keys = ["facilityId", "studentId", "deviceId", "sessionId", "captureStreamId"];
  const captures = details.filter(detail => keys.every(key => detail.capture[key] === scope[key]) && detail.run.slotIdPrefix === scope.planId && Date.parse(detail.capture.capturedAt) >= left && Date.parse(detail.capture.capturedAt) < right).sort((a, b) => a.slotOrdinal - b.slotOrdinal);
  assert.equal(captures.length, 45, "that_exact_closed_quarter_requires45_actual_captures");
  assert.equal(new Set(captures.map(d => d.capture.captureId)).size, 45);
  assert.equal(new Set(captures.map(d => d.slotOrdinal)).size, 45);
  for (let i = 0; i < captures.length; i++) {
    const detail = captures[i]; assertActualAnalysis(detail, model, contract);
    assert.equal(detail.local.status, "stored"); assert.equal(detail.local.ref.mimeType, "image/jpeg");
    assert.equal(detail.local.ref.captureId, detail.capture.captureId); assert.equal(detail.local.ref.contentHash, detail.capture.imageRef.contentHash);
    if (i) { assert.equal(detail.slotOrdinal - captures[i - 1].slotOrdinal, 1); assert.equal(Date.parse(detail.scheduledAt) - Date.parse(captures[i - 1].scheduledAt), 20000); }
  }
  assert.equal(batch.coverage.expectedObservations,45);assert.equal(batch.coverage.expectedCapturedObservations,45);
  assert.equal(batch.summary.counts.capturesReceived,45);assert.equal(batch.summary.counts.observationsReceived,45);
  for(const detail of captures){
    const runs=batch.runs.filter(run=>run.firstSlotOrdinal!==null&&detail.slotOrdinal>=run.firstSlotOrdinal&&detail.slotOrdinal<run.firstSlotOrdinal+run.count);
    assert.equal(runs.length,1,"each_actual_slot_must_match_exactly_one_frozen_run");const run=runs[0];
    assert.equal(Date.parse(run.firstAt)+(detail.slotOrdinal-run.firstSlotOrdinal)*run.stepMs,Date.parse(detail.capture.capturedAt));
    assert.equal(run.captured,true);assert.equal(run.received,true);
    assert.deepEqual(contract.decodeStudyFactorState(run.code),detail.analysis.submission.factors);
  }
  assert.deepEqual(batch.summary,contract.summarizeStudyIntervalRuns(batch,batch.runs),"shared_summary_must_preserve_actual_unknown_and_exclusion_denominators");
  const contentHash = digest(contract.canonicalStudyInterval(batch)), bodyHash = digest(contract.canonicalStudyInterval(row.value.submission));
  assert.equal(row.value.batchContentHash, contentHash); assert.equal(row.value.bodyHash, bodyHash);
  assert.ok(hasCompleteIntervalAck(row, contract), "whole_quarter_requires_all_submitted_ACK_lanes");
  assert.ok(row.value.batchReceipt); assert.equal(row.value.batchReceipt.batchId, batch.batchId);
  assert.equal(row.value.batchReceipt.intervalId, batch.intervalId); assert.equal(row.value.batchReceipt.revision, batch.revision); assert.equal(row.value.batchReceipt.contentHash, contentHash);
  return { batchId: batch.batchId, intervalId: batch.intervalId, revision: batch.revision, contentHash, bodyHash, scope, window: batch.window, captureIds: captures.map(d => d.capture.captureId), captureCount: 45, canonicalBatch: contract.canonicalStudyInterval(batch), originalReceipt: row.value.batchReceipt, originalRecentReceipt: row.value.recentReceipt };
}
export function freezeOutbox(rows, contract) {
  assert.ok(rows.length > 0, "original_frozen_outbox_must_not_be_empty");
  return rows.map(row => {
    const batch=row.value.submission.batch,recent=row.value.submission.recentState,canonicalBody=contract.canonicalStudyInterval(row.value.submission);
    assert.equal(row.value.bodyHash,digest(canonicalBody));assert.equal(row.value.batchContentHash,digest(contract.canonicalStudyInterval(batch)));
    assert.equal(row.value.recentContentHash,recent===null?null:digest(contract.canonicalStudyInterval(recent)));
    if(row.value.batchReceipt!==null){const ack={status:"accepted",receipt:row.value.batchReceipt};assert.ok(contract.validateStudyIntervalResult(ack).ok&&contract.studyIntervalReceiptMatches(batch,ack,row.value.batchContentHash));}
    if(row.value.recentReceipt!==null){const ack={status:"accepted",receipt:row.value.recentReceipt};assert.ok(recent!==null&&contract.validateStudyRecentStateResult(ack).ok&&ack.receipt.snapshotId===recent.snapshotId&&ack.receipt.contentHash===row.value.recentContentHash);}
    assert.equal(row.id,batch.batchId);assert.ok(row.owner);
    return { batchId:batch.batchId,intervalId:batch.intervalId,revision:batch.revision,owner:row.owner,scope:batch.scope,bodyHash:row.value.bodyHash,contentHash:row.value.batchContentHash,canonicalBody,canonicalBatch:contract.canonicalStudyInterval(batch),originalReceipt:row.value.batchReceipt,
      recentRequired:recent!==null,recentSnapshotId:recent?.snapshotId??null,recentContentHash:row.value.recentContentHash,originalRecentReceipt:row.value.recentReceipt,deliveryExpiresAt:row.value.deliveryExpiresAt };
  });
}
export function assertFrozenRecovery(original,current,options,contract) {
  assert.ok(original.length>0&&current.length>0,"recovery_cannot_pass_on_an_empty_outbox");
  const pending=original.filter(row=>row.originalReceipt===null);assert.ok(pending.length>0,"a_genuine_never_ACKed_partial_is_required");
  for(const old of original){
    const matches=current.filter(row=>row.id===old.batchId);assert.equal(matches.length,1);const row=matches[0];
    assert.deepEqual(row.owner,old.owner);assert.equal(contract.canonicalStudyInterval(row.value.submission),old.canonicalBody);
    assert.equal(row.value.bodyHash,old.bodyHash);assert.equal(row.value.batchContentHash,old.contentHash);assert.equal(row.value.recentContentHash,old.recentContentHash);
    assert.ok(hasCompleteIntervalAck(row,contract),"whole_recovery_requires_all_submitted_ACK_lanes");
    const receipt=row.value.batchReceipt;assert.ok(receipt);assert.equal(receipt.batchId,old.batchId);assert.equal(receipt.contentHash,old.contentHash);
    if(old.originalReceipt)assert.deepEqual(receipt,old.originalReceipt);
    else {const received=Date.parse(receipt.receivedAt);assert.ok(received>Date.parse(options.firstCutoff)&&received<Date.parse(options.secondCutoff),"first_late_ACK_must_land_after22_before02");assert.ok(received>Date.parse(options.profileValidUntil),"original_profile_must_really_have_expired_before_first_late_ACK");}
    assert.equal(row.value.submission.recentState!==null,old.recentRequired);
    if(old.recentRequired){const recent=row.value.recentReceipt;assert.equal(recent.snapshotId,old.recentSnapshotId);assert.equal(recent.contentHash,old.recentContentHash);
      if(old.originalRecentReceipt)assert.deepEqual(recent,old.originalRecentReceipt);
      else{const received=Date.parse(recent.receivedAt);assert.ok(received>Date.parse(options.firstCutoff)&&received<Date.parse(options.secondCutoff),"first_late_recent_ACK_must_land_after22_before02");assert.ok(received>Date.parse(options.profileValidUntil),"original_profile_must_expire_before_first_late_recent_ACK");}
    }else{assert.equal(row.value.recentReceipt,null);assert.equal(old.originalRecentReceipt,null);}
  }
  const lost=options.lost;assert.ok(lost,"actual_committed_reply_loss_witness_required");
  const recovered=current.find(row=>row.id===lost.request.batch.batchId);assert.ok(recovered);assert.equal(contract.canonicalStudyInterval(recovered.value.submission),contract.canonicalStudyInterval(lost.request));assert.deepEqual(recovered.value.batchReceipt,lost.response.batch.receipt);
  if(lost.request.recentState!==null)assert.deepEqual(recovered.value.recentReceipt,lost.response.recentState.receipt);
  else assert.equal(recovered.value.recentReceipt,null);
  const retries=options.requests.filter(request=>request.batchId===lost.request.batch.batchId);assert.ok(retries.length>=2,"lost_actual_ACK_requires_real_identical_retry");
  for(const request of retries)assert.equal(contract.canonicalStudyInterval(JSON.parse(request.body)),contract.canonicalStudyInterval(lost.request));
}
export function parseArgs(argv) {
  const values = {};
  for (let i = 0; i < argv.length; i += 2) {
    const name = argv[i];
    assert.ok(["--source", "--base-sha", "--assets-root", "--output", "--case"].includes(name) && !Object.hasOwn(values, name) && argv[i + 1], "invalid_rehearsal_arguments");
    values[name] = argv[i + 1];
  }
  assert.match(values["--base-sha"] ?? "", /^[a-f0-9]{40}$/);
  assert.ok(["smoke", "full", "offline-resume", "photo-tail", "continuation"].includes(values["--case"] ?? "smoke"));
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
async function folderSnapshot(approvedFolder) {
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
  const approvedFolder=resolve(args.assets,".local/student-study-capture-2026-11-03/browser/test-folder");
  const state = { status: "running", mode: args.mode, source: args.source, callerDeclaredBase: args.base, startedAt: new Date().toISOString(), limitations: ["Synthetic PNG-backed MediaStream; actual camera JPEG and A/WASM, no physical camera or accuracy approval", "Explicit1h lab lease/stream/profile; not default10m uninterrupted operation", "full alone requests the real16–17min experiment; continuation checks only short capture plus remaining time/owner transitions"] };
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
    const manifestPath=resolve(args.assets,rehearsalAssets.manifest),manifestBytes=await readFile(manifestPath),manifest=JSON.parse(manifestBytes);
    assert.equal(digest(manifestBytes),rehearsalAssets.manifestSha256);
    assert.equal(manifest.researchOnly, true); assert.equal(manifest.provider, "wasm");
    assert.equal(manifest.behavior.modelArtifactSha256, rehearsalAssets.artifactHash);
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
    const imageNames = rehearsalAssets.images;
    const images = [];
    for (const pin of imageNames) {
      const name=pin.name;
      assert.match(name, /^[a-zA-Z0-9._-]+\.png$/);
      const bytes = await readFile(resolve(args.assets, rehearsalAssets.imageRoot, name)), url = "/rehearsal-input/" + name;
      assert.equal(digest(bytes),pin.sha256,"pinned_synthetic_PNG_changed");
      await mkdir(dirname(resolve(publicRoot, url.slice(1))), { recursive: true }); await writeFile(resolve(publicRoot, url.slice(1)), bytes);
      images.push({ name, url, sha256: digest(bytes) });
    }
    await writeFile(resolve(args.output, "fixture-input.json"), JSON.stringify({ schemaVersion: 1, mode: args.mode, manifestUrl, manifestSha256: digest(manifestBytes), model: manifest.behavior, publicRoot, approvedFolder, images, assets: pins }, null, 2));
    const before = await folderSnapshot(approvedFolder); await writeFile(resolve(args.output, "folder-before.json"), JSON.stringify(before, null, 2));
    const env = { ...process.env, RHV_DEVICE_FIRST_REHEARSAL: "1", RHV_DEVICE_FIRST_REHEARSAL_OUTPUT: args.output };
    assert.ok(env.JAVA_HOME && env.RHV_CHROME_NODE && env.RHV_PLAYWRIGHT_MODULE && env.RHV_CHROME_PATH, "explicit_java_node_chrome_environment_required");
    const browserHash=createHash("sha256");for await(const chunk of createReadStream(env.RHV_CHROME_PATH))browserHash.update(chunk);
    state.runtime={node:process.version,javaHome:env.JAVA_HOME,chromeExecutable:env.RHV_CHROME_PATH,chromeExecutableSha256:browserHash.digest("hex"),playwrightModule:env.RHV_PLAYWRIGHT_MODULE};
    try{const metadata=JSON.parse(await readFile(resolve(args.assets,".local/wi07-tooling/browser.json"),"utf8"));if(metadata.executablePath===env.RHV_CHROME_PATH)state.runtime.browserDistribution=metadata;}catch(error){if(error.code!=="ENOENT")throw error;}
    await save();
    await command(["pnpm", "--filter", "@runners-high/contracts", "build"], args.source, env, resolve(args.output, "contracts"));
    try {
      await command(["./gradlew", "--offline", "--no-daemon", "test", "--rerun", "--tests", "*DeviceFirstStudyRehearsalMysqlTest"], resolve(args.source, "backend"), env, resolve(args.output, "gradle"));
    } finally {
      const xml = resolve(args.source, "backend/build/test-results/test/TEST-com.runnershigh.service.observations.DeviceFirstStudyRehearsalMysqlTest.xml");
      try { await copyFile(xml, resolve(args.output, "junit.xml")); } catch (error) { if (error.code !== "ENOENT") state.xmlCopyError = error.message; }
      const after = await folderSnapshot(approvedFolder); await writeFile(resolve(args.output, "folder-after.json"), JSON.stringify(after, null, 2));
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
