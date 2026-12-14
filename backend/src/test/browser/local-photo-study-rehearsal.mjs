/* global document, location, navigator, indexedDB, performance, URL, Blob, createImageBitmap, crypto, sessionStorage, setInterval, clearInterval */
import assert from "node:assert/strict";
import { access, readFile, rename, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { basename, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { pathToFileURL } from "node:url";
import { sha256 } from "../../../../scripts/service/rehearse-local-photo-study.mjs";

const [frontend, springPort, output] = process.argv.slice(2);
const fixture = JSON.parse(await readFile(resolve(output, "fixture.json"), "utf8"));
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
assert.ok(password && process.env.RHV_PLAYWRIGHT_MODULE && process.env.RHV_CHROME_PATH);
delete process.env.RHV_BROWSER_FIXTURE_PASSWORD;
const require = createRequire(pathToFileURL(resolve(frontend, "package.json")));
const contract = require("@runners-high/contracts");
const { canonicalStudyInterval: canonical } = contract;
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
const origin = "http://127.0.0.1:39722";
const exists = path => access(path).then(() => true, error => {
  if (error.code === "ENOENT") return false;
  throw error;
});
const checks = {}, photoRequests = [], syncRequests = [], errors = [];
let server, studentContext, student, teacherBrowser, teacherContext, teacher;
let lateIds = new Set(), dropReply = true, lostReply;
const initialClockOffset = fixture.wallOffsetMs;
let writeId = 0;
const redact = value => String(value).replaceAll(password, "[password-redacted]");

async function write(name, value) {
  const path = resolve(output, name), temp = path + "." + ++writeId + ".tmp";
  await writeFile(temp, JSON.stringify(value, null, 2));
  await rename(temp, path);
}

async function waitFor(label, read, predicate, timeout = 90_000) {
  const deadline = performance.now() + timeout;
  while (performance.now() < deadline) {
    if (await exists(resolve(output, "manual-abort.json"))) throw new Error("Native folder trial interrupted");
    const value = await read();
    if (predicate(value)) return value;
    await delay(150);
  }
  throw new Error("Timed out: " + label);
}

async function control(name, timeout) {
  const path = resolve(output, name);
  await waitFor(name, () => exists(path), Boolean, timeout);
  return JSON.parse(await readFile(path, "utf8"));
}

function observe(page) {
  page.on("request", request => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith("/api/") && /\/(evidence|interval-evidence)(\/|$)/.test(path)) photoRequests.push(path);
  });
  page.on("pageerror", error => errors.push(redact(error.message)));
}

async function browserClock(page, serverNow) {
  const offset = serverNow - Date.now();
  await page.evaluate(offset => {
    sessionStorage.setItem("rhv-rehearsal-clock", String(offset));
    globalThis.__rehearsalOffset = offset;
  }, offset);
}

function setupBrowser({ offset, images, leaseTtlMs }) {
  const NativeDate = Date;
  // Use monotonic time and real capture timers. Only advance wall time between stopped captures.
  const saved = location.origin === "http://127.0.0.1:39722" ? sessionStorage.getItem("rhv-rehearsal-clock") : null;
  globalThis.__rehearsalOffset = saved === null ? offset : Number(saved);
  // Keep the virtual wall clock on one monotonic axis between explicit time jumps.
  const wallAnchor = NativeDate.now(), monotonicAnchor = performance.now();
  const now = () => Math.round(wallAnchor + performance.now() - monotonicAnchor + globalThis.__rehearsalOffset);
  globalThis.Date = new Proxy(NativeDate, {
    construct(target, args) { return Reflect.construct(target, args.length ? args : [now()]); },
    apply() { return new NativeDate(now()).toString(); },
    get(target, key) { return key === "now" ? now : Reflect.get(target, key); },
  });
  if (!images) return;
  // The fixture grants a one-hour lease. Advance only its scheduled renewal
  // to exercise the genuine browser-to-Spring rotation without a half-hour wait.
  const nativeSetTimeout = globalThis.setTimeout;
  globalThis.setTimeout = (callback, ms, ...args) => {
    if (ms > leaseTtlMs * 0.45 && ms <= leaseTtlMs / 2 && typeof callback === "function") {
      const timeout = nativeSetTimeout(callback, ms, ...args);
      globalThis.__rehearsalRenewLease = () => {
        globalThis.clearTimeout(timeout);
        globalThis.__rehearsalRenewLease = null;
        callback(...args);
      };
      return timeout;
    }
    return nativeSetTimeout(callback, ms, ...args);
  };
  globalThis.__rehearsalCamera = { boundary: null };
  Object.defineProperty(navigator.mediaDevices, "getUserMedia", { configurable: true, value: async () => {
    const { boundary } = globalThis.__rehearsalCamera;
    const bitmaps = await Promise.all(images.map(async ({ url, sha256: expectedHash }) => {
      const response = await fetch(url);
      if (!response.ok) throw new Error("Synthetic image could not be loaded");
      const bytes = await response.arrayBuffer();
      const digest = await crypto.subtle.digest("SHA-256", bytes);
      const hash = Array.from(new Uint8Array(digest), value => value.toString(16).padStart(2, "0")).join("");
      if (hash !== expectedHash) throw new Error("Synthetic image changed");
      return createImageBitmap(new Blob([bytes], { type: "image/png" }));
    }));
    const canvas = document.createElement("canvas");
    canvas.width = bitmaps[0].width;
    canvas.height = bitmaps[0].height;
    const paint = canvas.getContext("2d"), stream = canvas.captureStream(15);
    const track = stream.getVideoTracks()[0];
    const draw = () => paint.drawImage(bitmaps[Date.now() < boundary ? 0 : 1], 0, 0);
    draw();
    const timer = setInterval(() => {
      if (track.readyState !== "ended") draw();
      else {
        clearInterval(timer);
        for (const bitmap of bitmaps) bitmap.close();
      }
    }, 50);
    return stream;
  } });
}

async function snapshot() {
  return student.evaluate(async () => {
    const state = {};
    const names = (await indexedDB.databases()).map(db => db.name).filter(name => /^rhv-(study-details|photos)/.test(name));
    for (const name of names) {
      const db = await new Promise((done, reject) => {
        const request = indexedDB.open(name);
        request.onsuccess = () => done(request.result);
        request.onerror = () => reject(request.error);
      });
      try {
        const stores = [...db.objectStoreNames];
        const tx = db.transaction(stores, "readonly");
        const complete = new Promise((done, reject) => {
          tx.oncomplete = done;
          tx.onabort = () => reject(tx.error);
        });
        const entries = await Promise.all(stores.map(key => new Promise((done, reject) => {
          const request = tx.objectStore(key).getAll();
          request.onsuccess = () => done([key, key === "folders" ? request.result.map(row => row.handle.name) : request.result]);
          request.onerror = () => reject(request.error);
        })));
        await complete;
        state[name] = Object.fromEntries(entries);
      } finally { db.close(); }
    }
    return state;
  });
}

const records = (state, table) => Object.values(state).flatMap(database => database[table] ?? []);
const detailsFor = (state, planId) => records(state, "details").filter(row => row.run.slotIdPrefix === planId);
const outboxFor = (state, planId) => records(state, "documents").filter(row =>
  row.namespace === "interval-outbox" && row.value.submission.batch.scope.planId === planId);
const receiptsFor = (state, namespace) => new Map(records(state, "documents")
  .filter(row => row.namespace === namespace).map(row => [row.id, row.value]));

function acked(state, rows) {
  const batchAcks = receiptsFor(state, "interval-batch-acks");
  const recentAcks = receiptsFor(state, "interval-recent-acks");
  return rows.length > 0 && rows.every(row => {
    const entry = row.value;
    const batch = batchAcks.get(row.id);
    const recent = entry.submission.recentState && recentAcks.get(entry.submission.recentState.snapshotId);
    return entry.state === "acknowledged" && batch?.contentHash === entry.batchContentHash
      && (entry.submission.recentState === null || recent?.contentHash === entry.recentContentHash);
  });
}

function responseFor(page, path, method, predicate = () => true) {
  return page.waitForResponse(response => new URL(response.url()).pathname === path
    && response.request().method() === method && predicate(response));
}

async function login(page, account) {
  await page.getByLabel("아이디", { exact: true }).fill(account + ".login");
  await page.getByLabel("비밀번호", { exact: true }).fill(password);
  const response = responseFor(page, "/api/auth/login", "POST");
  await page.getByRole("button", { name: "로그인", exact: true }).click();
  assert.equal((await response).status(), 204);
  await page.waitForURL(account === "student" ? "**/student" : "**/supervisor");
}

async function showReport(serverNow, revision) {
  await teacherContext?.close();
  teacherContext = await teacherBrowser.newContext();
  await teacherContext.addInitScript(setupBrowser, { offset: serverNow - Date.now() });
  teacher = await teacherContext.newPage();
  observe(teacher);
  await teacher.goto(origin);
  await login(teacher, "teacher");
  await teacher.goto(origin + "/supervisor/daily-report");
  const daily = teacher.getByRole("region", { name: "교사 일일 보고", exact: true });
  await daily.getByLabel("운영일", { exact: true }).fill(fixture.day);
  await daily.getByRole("button", { name: "보고 조회", exact: true }).click();
  await daily.getByRole("button", { name: new RegExp(`^Student · 발행본 ${revision} · `) }).click();
  return daily.getByRole("region", { name: "학생 보고", exact: true });
}

async function verifyFiles(state, planId) {
  const photos = records(state, "photos");
  return Promise.all(detailsFor(state, planId).map(async row => {
    assert.equal(row.local.status, "stored");
    assert.ok(contract.validateObservationEnvelope(row.analysis).ok);
    const analysis = row.analysis.submission;
    assert.equal(analysis.inferenceStatus, "success");
    assert.equal(analysis.captureId, row.capture.captureId);
    assert.deepEqual(analysis.model, fixture.model);
    assert.ok(contract.isFiveFactorObservation(analysis.factors));
    const { ref, fileName } = photos.find(entry => entry.ref.captureId === row.capture.captureId) ?? {};
    assert.ok(ref && /^rhv-[a-f0-9]{64}\.jpg$/.test(fileName));
    assert.equal(ref.evidenceId, row.capture.imageRef.evidenceId);
    const bytes = await readFile(resolve(fixture.approvedFolder, fileName));
    assert.equal(bytes.length, ref.byteSize);
    assert.equal(bytes.subarray(0, 3).toString("hex"), "ffd8ff");
    assert.equal(sha256(bytes), ref.contentHash);
    assert.equal(Date.parse(ref.localExpiresAt) - Date.parse(ref.retentionAnchor.startedAt), 7 * 86_400_000);
    return { fileName, ref, factors: analysis.factors, detailExpiresAt: row.expiresAt };
  }));
}

async function beginCapture(capture, boundary) {
  await student.evaluate(at => { globalThis.__rehearsalCamera.boundary = at; }, boundary);
  await capture.getByRole("button", { name: "카메라 준비", exact: true }).click();
  const started = responseFor(student, "/api/observations/capture-plan-events", "POST",
    r => r.request().postDataJSON().kind === "start");
  await capture.getByRole("button", { name: "사진 촬영 시작", exact: true }).click();
  const response = await started;
  assert.equal(response.status(), 201);
  assert.equal((await response.json()).receipt.verification, "verified");
  return response.request().postDataJSON().planId;
}

async function lookup(capture, evidenceId) {
  const section = capture.locator("details").filter({ hasText: "이 기기의 근거 사진 찾기" });
  if (await section.getAttribute("open") === null) await section.locator("summary").click();
  await section.getByLabel("사진 참조 ID", { exact: true }).fill(evidenceId);
  await section.getByRole("button", { name: "사진 찾기", exact: true }).click();
  const status = section.getByRole("status");
  await status.waitFor();
  return status.innerText();
}

let status = "failed", fatal;
try {
  // The native folder and clock checkpoints predate product auto-start.
  process.env.VITE_MANUAL_CAPTURE_REHEARSAL = "true";
  process.env.VITE_STUDENT_INTERVAL_SYNC = "true";
  process.env.VITE_STUDY_MODEL_MANIFEST_URL = fixture.manifestUrl;
  server = await createServer({
    root: frontend, configFile: resolve(frontend, "vite.config.ts"),
    publicDir: fixture.publicRoot, cacheDir: resolve(output, "vite-cache"),
    server: { host: "127.0.0.1", port: 39722, strictPort: true, hmr: false,
      proxy: { "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false } } },
  });
  await server.listen();
  studentContext = await chromium.launchPersistentContext(resolve(output, "chrome-profile"), {
    executablePath: process.env.RHV_CHROME_PATH, headless: false, viewport: { width: 1440, height: 1100 },
    args: ["--disable-background-networking", "--disable-component-update", "--no-proxy-server"],
  });
  await studentContext.addInitScript(setupBrowser, { offset: initialClockOffset, images: fixture.images, leaseTtlMs: fixture.labTtlMs });
  await studentContext.route("**/api/study-intervals/sync", async route => {
    const body = route.request().postData(), submission = JSON.parse(body);
    const { batch } = submission;
    if (!lateIds.has(batch.batchId)) { await route.continue(); return; }
    const response = await route.fetch();
    try {
      const json = await response.json();
      const witness = {
        batchId: batch.batchId, wireBodySha256: sha256(body), submissionSha256: sha256(canonical(submission)),
        status: response.status(), body: json,
      };
      syncRequests.push(witness);
      if (dropReply && response.ok() && json.batch.status === "accepted") {
        dropReply = false;
        lostReply = witness;
        await route.abort("failed");
      } else await route.fulfill({ response, json });
    } finally { await response.dispose(); }
  });
  student = studentContext.pages()[0];
  observe(student);
  student.setDefaultTimeout(65_000);
  await student.goto(origin);
  await login(student, "student");
  await student.goto(origin + "/student/study");
  await student.getByRole("button", { name: "학습 시작", exact: true }).click();
  await student.getByRole("button", { name: "휴식하기", exact: true }).waitFor();
  const capture = student.getByRole("region", { name: "내 학습 사진", exact: true });
  await capture.getByRole("button", { name: "저장 폴더 선택", exact: true }).waitFor();
  await student.bringToFront();
  await student.evaluate(() => { document.title = "로컬 사진 리허설 · 39722"; });
  await write("picker-ready.json", { title: await student.title(), origin, folder: fixture.approvedFolder });
  assert.equal((await control("choose-folder.json", 240_000)).origin, origin);
  await capture.getByRole("button", { name: "저장 폴더 선택", exact: true }).click();
  await capture.locator(".capture-checks > span").first().getByText("준비됨", { exact: true }).waitFor({ timeout: 150_000 });

  assert.deepEqual(records(await snapshot(), "folders"), [basename(fixture.approvedFolder)], "Selected the wrong rehearsal folder");
  await write("folder-ready.json", { ready: true });
  const phase = await control("capture-clock.json");
  await browserClock(student, phase.serverNow);
  await capture.getByRole("button", { name: "촬영 준비", exact: true }).click();
  await capture.locator(".capture-checks > span").nth(3).getByText("준비됨", { exact: true }).waitFor();

  const plan = await beginCapture(capture, phase.boundary);
  assert.ok(await student.evaluate(() => Date.now()) < phase.boundary, "START missed the chosen 15-minute boundary");
  const beforeBoundary = row => Date.parse(row.value.submission.batch.window.end) <= phase.boundary;
  await waitFor("closed 15-minute window accepted", snapshot,
    state => acked(state, outboxFor(state, plan).filter(beforeBoundary)), 150_000);
  await waitFor("actual A analyzed 5 late JPEGs", snapshot, state => detailsFor(state, plan)
    .filter(row => Date.parse(row.capture.capturedAt) >= phase.boundary && row.analysis?.submission.inferenceStatus === "success").length >= 5,
  160_000);
  const verifiedStop = responseFor(student, "/api/observations/capture-plan-events", "POST", response => {
    const event = response.request().postDataJSON();
    return event.kind === "stop" && event.planId === plan && response.ok();
  });
  const verifiedRestart = responseFor(student, "/api/observations/capture-plan-events", "POST", response => {
    const event = response.request().postDataJSON();
    return event.kind === "start" && event.planId !== plan && response.ok();
  });
  await student.evaluate(() => globalThis.__rehearsalRenewLease());
  const [oldStop, restart] = await Promise.all([verifiedStop, verifiedRestart]);
  assert.equal(oldStop.request().postDataJSON().reason, "connection_renewed");
  const verifiedOldEnd = (await oldStop.json()).receipt;
  assert.equal(verifiedOldEnd.verification, "verified");
  assert.equal((await restart.json()).receipt.verification, "verified");
  const restartedPlan = restart.request().postDataJSON().planId;
  const planIds = [plan, restartedPlan];
  const contributions = state => planIds.flatMap(id => outboxFor(state, id));
  await waitFor("A analyzed five JPEGs on the renewed stream", snapshot,
    state => detailsFor(state, restartedPlan).filter(row => row.analysis?.submission.inferenceStatus === "success").length >= 5);
  checks.leaseRenewal = { oldPlanId: plan, newPlanId: restartedPlan, verifiedStop: true, verifiedStart: true };
  await studentContext.setOffline(true);
  assert.equal(await student.evaluate(() => navigator.onLine), false);
  const stop = capture.getByRole("button", { name: "촬영 중지", exact: true });
  if (await stop.isEnabled()) await stop.click();
  const stopped = await waitFor("both plans stopped and sealed", snapshot, state =>
    planIds.every(id => records(state, "plans").some(row => row.start.planId === id && row.stop))
    && outboxFor(state, plan).length > 1 && outboxFor(state, restartedPlan).length > 0);
  const rows = contributions(stopped);
  const continued = outboxFor(stopped, restartedPlan).map(row => row.value.submission.batch).filter(row => row.renewal);
  assert.equal(continued.length, 1, "Only the successor's first interval carries the verified renewal reference");
  assert.deepEqual(continued[0].renewal, {
    previousPlanId: plan, previousPlanStoppedAt: verifiedOldEnd.occurredAt,
    previousCaptureStreamId: oldStop.request().postDataJSON().captureStreamId,
  });
  checks.leaseRenewal.linkedInterval = continued[0].intervalId;
  const acknowledged = receiptsFor(stopped, "interval-batch-acks");
  const earlyRows = rows.filter(row => acknowledged.has(row.id));
  assert.ok(acked(stopped, earlyRows));
  assert.ok(earlyRows.some(beforeBoundary));
  assert.ok(earlyRows.some(row => !beforeBoundary(row) && row.value.submission.batch.scope.planId === plan));
  const frozen = row => {
    assert.ok(contract.validateStudyIntervalSyncSubmission(row.value.submission).ok);
    const submissionSha256 = sha256(canonical(row.value.submission));
    assert.equal(submissionSha256, row.value.bodyHash);
    return { batchId: row.id, contentHash: row.value.batchContentHash, submissionSha256, candidates: row.value.submission.batch.candidates };
  };
  const early = earlyRows.map(frozen);
  const late = rows.filter(row => !acknowledged.has(row.id)).map(frozen);
  assert.ok(late.length > 0);
  assert.ok(late.every(row => outboxFor(stopped, restartedPlan).some(entry => entry.id === row.batchId)));
  lateIds = new Set(late.map(row => row.batchId));
  const files = (await Promise.all(planIds.map(id => verifyFiles(stopped, id)))).flat();
  const lateFiles = files.filter(file => Date.parse(file.ref.capturedAt) >= phase.boundary);
  // Check that both the earlier and renewed evidence remain tied to their own source plans.
  const expectedEvidence = early.flatMap(row => row.candidates).map(candidate => candidate.evidenceId);
  assert.ok(lateFiles.some(file => expectedEvidence.includes(file.ref.evidenceId)), "Expected prior-plan evidence from repeated actual A observations");
  const renewedEvidence = late.flatMap(row => row.candidates).map(candidate => candidate.evidenceId);
  assert.ok(renewedEvidence.length > 0, "The verified renewal must preserve replacement-plan evidence eligibility");
  const lastLocalExpiry = Math.max(...files.flatMap(file => [Date.parse(file.ref.localExpiresAt), file.detailExpiresAt]));
  checks.earlyPhotos = files.length - lateFiles.length;
  checks.latePhotos = lateFiles.length;
  await write("capture-stopped.json", { planId: plan, restartedPlan, early, late, lastLocalExpiry, files });

  teacherBrowser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true });
  const first = await control("first-published.json");
  const firstReport = await showReport(first.serverNow, 1);
  const shown = await waitFor("original photo reference in revision 1", () => firstReport.locator("li code").allTextContents(),
    ids => ids.some(id => expectedEvidence.includes(id)));
  assert.ok(shown.length <= 3);
  assert.equal(await firstReport.locator("img, a[href^='file:']").count(), 0);
  await firstReport.getByRole("button", { name: "이 발행본 확인", exact: true }).click();
  await firstReport.getByText(/내 확인 완료/).waitFor();
  await write("first-confirmed.json", { revision: 1 });
  await control("reconnect.json").then(phase => browserClock(student, phase.serverNow));
  const stopAck = responseFor(student, "/api/observations/capture-plan-events", "POST",
    r => r.request().postDataJSON().kind === "stop" && r.request().postDataJSON().planId === restartedPlan && r.ok());
  await studentContext.setOffline(false);
  await student.getByText("학습 기기 연결됨", { exact: true }).waitFor();
  await capture.getByRole("button", { name: "전송 다시 확인", exact: true }).click();
  const restored = await waitFor("native ACK archives after reconnect", snapshot,
    state => acked(state, contributions(state)));
  await stopAck;
  assert.ok(lostReply, "The server's successful first reply was not interrupted");
  const duplicate = syncRequests.find(row => row.batchId === lostReply.batchId && row.body.batch.status === "duplicate");
  assert.ok(duplicate, "Expected the retry to reuse the original receipt");
  assert.equal(duplicate.wireBodySha256, lostReply.wireBodySha256);
  assert.deepEqual(duplicate.body.batch.receipt, lostReply.body.batch.receipt);
  assert.deepEqual(duplicate.body.recentState.receipt, lostReply.body.recentState.receipt);
  const batches = late.map(frozen => {
    const ack = receiptsFor(restored, "interval-batch-acks").get(frozen.batchId);
    assert.equal(ack.contentHash, frozen.contentHash);
    const attempts = syncRequests.filter(row => row.batchId === frozen.batchId);
    assert.ok(attempts.length && attempts.every(row => row.submissionSha256 === frozen.submissionSha256));
    return { batchId: frozen.batchId, contentHash: frozen.contentHash, attempts: attempts.length };
  });
  await write("recovered.json", { batches, lostReply, duplicate });
  checks.recoveredBatches = batches;

  const second = await control("second-published.json");
  await browserClock(student, second.serverNow);
  const secondReport = await showReport(second.serverNow, 2);
  await secondReport.getByRole("button", { name: "이 발행본 확인", exact: true }).waitFor();
  const renewedEvidenceShown = await waitFor("evidence from the recovered renewal appears in revision 2",
    () => secondReport.locator("li code").allTextContents(), ids => ids.some(id => renewedEvidence.includes(id)));
  assert.ok(renewedEvidenceShown.length <= 3);
  const renewedFile = lateFiles.find(file => renewedEvidence.includes(file.ref.evidenceId) && renewedEvidenceShown.includes(file.ref.evidenceId));
  assert.ok(renewedFile);
  assert.ok((await lookup(capture, renewedFile.ref.evidenceId)).includes(renewedFile.fileName));
  checks.renewedEvidence = { evidenceId: renewedFile.ref.evidenceId, sha256: renewedFile.ref.contentHash };

  const chosen = lateFiles.find(file => shown.includes(file.ref.evidenceId));
  assert.ok(chosen && basename(chosen.fileName) === chosen.fileName);
  assert.equal(await secondReport.locator("img, a[href^='file:']").count(), 0);
  assert.match(await lookup(capture, chosen.ref.evidenceId), new RegExp(chosen.fileName.replace(".", "\\.")));
  assert.equal(sha256(await readFile(resolve(fixture.approvedFolder, chosen.fileName))), chosen.ref.contentHash);
  checks.chosenEvidence = { evidenceId: chosen.ref.evidenceId, sha256: chosen.ref.contentHash, refCount: shown.length };
  await write("second-checked.json", { ...checks.chosenEvidence, revision: 2 });

  const expiry = await control("expiry.json");
  await browserClock(student, expiry.serverNow);
  // Authenticate again after the virtual week while preserving the same browser profile and folder grant.
  await student.reload();
  await login(student, "student");
  await student.goto(origin + "/student/study");
  await student.getByText("학습 기기 연결됨", { exact: true }).waitFor();
  const folder = capture.locator(".capture-checks > span").first();
  await folder.getByText(/^(준비됨|권한 필요)$/).waitFor();
  if (await folder.getByText("권한 필요", { exact: true }).count()) {
    await student.bringToFront();
    await write("regrant-ready.json", { origin, folder: fixture.approvedFolder });
    await capture.getByRole("button", { name: "폴더 권한 허용", exact: true }).click();
  }
  await folder.getByText("준비됨", { exact: true }).waitFor({ timeout: 150_000 });
  await capture.getByRole("button", { name: "지난 사진 정리 다시 확인", exact: true }).click();
  await waitFor("owned files removed by app", async () => Promise.all(files.map(file => exists(resolve(fixture.approvedFolder, file.fileName)))),
    found => found.every(value => !value));
  await waitFor("owned detailed records expired", snapshot,
    state => !records(state, "details").some(row => planIds.includes(row.run.slotIdPrefix)));
  const expired = await lookup(capture, chosen.ref.evidenceId);
  assert.match(expired, /보관 기간이 지났습니다|찾을 수 없습니다/);
  const retained = await showReport(expiry.serverNow, 2);
  await retained.getByRole("button", { name: "이전 학생 발행본 보기", exact: true }).click();
  await retained.getByText(chosen.ref.evidenceId, { exact: true }).waitFor();
  checks.expiry = { removedPhotos: files.length, localResult: expired, retainedReportReference: true };
  await write("expiry-checked.json", checks.expiry);
  assert.deepEqual(photoRequests, []);
  assert.deepEqual(errors, []);
  status = "pass";
} catch (error) {
  fatal = redact(error.stack);
  process.exitCode = 1;
  if (student) {
    await write("failure-idb.json", await snapshot().catch(() => ({})));
    await student.screenshot({ path: resolve(output, "failure-student.png") }).catch(() => {});
  }
  if (teacher) await teacher.screenshot({ path: resolve(output, "failure-teacher.png") }).catch(() => {});
} finally {
  await write("browser-result.json", { status, checks, errors, photoRequests, syncRequests, ...(fatal && { error: fatal }) });
  await studentContext?.close();
  await teacherContext?.close();
  await teacherBrowser?.close();
  await server?.close();
}
