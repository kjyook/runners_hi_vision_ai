/* global URL, performance, navigator, indexedDB, AbortController, atob, window, Event, document */
// These browser identifiers are evaluated inside native Chrome callbacks.
import assert from "node:assert/strict";
import { access, mkdir, readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { setTimeout as delay } from "node:timers/promises";

// WI06 opt-in actual App integration only. Student transport/IDB/OPFS bootstrap is reused from
// the WI05 probe; this does not claim a camera, OS picker or automatic StudentWorkspace producer.
const [frontend, springPort, output] = process.argv.slice(2);
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
const sessionCookies = JSON.parse(process.env.RHV_BROWSER_FIXTURE_COOKIES ?? "null");
delete process.env.RHV_BROWSER_FIXTURE_COOKIES;
assert.ok(password && Array.isArray(sessionCookies) && sessionCookies.length && process.env.RHV_PLAYWRIGHT_MODULE && process.env.RHV_CHROME_PATH);
const redact = value => sessionCookies.reduce((text, cookie) => text.replaceAll(cookie.value, "[session-redacted]"), String(value).replaceAll(password, "[password-redacted]"));
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
await mkdir(output, { recursive: true });
const fixture = JSON.parse(await readFile(resolve(output, "fixture.json"), "utf8")), origin = "http://127.0.0.1:39946";
const server = await createServer({ mode: "legacy-photo-transfer-test", root: frontend, configFile: resolve(frontend, "vite.config.ts"), cacheDir: resolve(output, "vite-cache"),
  plugins: [{ name: "wi06-native-module-fixture", configureServer(vite) { vite.middlewares.use("/__wi06-native-modules", (_request, response) => { response.setHeader("Content-Type", "text/html"); response.end("<!doctype html><title>Explicit WI06 native module fixture</title><p>Synthetic OPFS/module test. No camera, OS picker or StudentWorkspace producer claim.</p>"); }); } }],
  server: { host: "127.0.0.1", port: 39946, strictPort: true, hmr: false, proxy: { "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false } } } });
const exists = async file => { try { await access(resolve(output, file)); return true; } catch { return false; } };
const waitFile = async file => { const deadline = Date.now() + 45000; while (!await exists(file)) { assert.ok(Date.now() < deadline, "fixture control timeout: " + file); await delay(50); } };
const preRoot = `/api/interval-evidence/facility/${fixture.day}/students/student`;
const observationRoot = `/api/study-observations/facility/${fixture.day}`;
const reportRoot = `/api/reports/facility/${fixture.day}/students/student/${fixture.target.reportId}/revisions/1/evidence`;
const exactList = reportRoot + "?facilityRevision=" + fixture.target.facilityRevision;
const list = async path => teacher.evaluate(async path => { const response = await fetch(path); return { status: response.status, proof: response.headers.get("X-RHV-Directory-Version"), body: await response.json() }; }, path);
let browser, teacher, student;
const checks = [], errors = [], evidenceRequests = [];
const report = { status: "running", browser: "native Google Chrome", app: "frontend/src/App.tsx", checks,
  limits: ["Synthetic normal32x24 JPEG and compact behavior/quality fixtures; no camera/model accuracy/A claim", "Student production PhotoPass/coordinator/transport and native IDB/OPFS run on a fixture module page using a genuine test session; no OS folder picker or automatic StudentWorkspace/producer end-to-end claim", "Actual recent30 ACK is prepared by genuine fixture sync; native module basic/photo ACK flow is a separate boundary inside this integration case", "Transition facility has explicit synthetic membership but no operating policy; policy_unavailable is expected, never fabricated observations"] };
try {
  await server.listen(); browser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1100 } });
  await context.addInitScript(() => { const active = new Set(), made = [], revoked = []; const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL); URL.createObjectURL = blob => { const url = create(blob); active.add(url); made.push(url); return url; }; URL.revokeObjectURL = url => { active.delete(url); revoked.push(url); return revoke(url); }; globalThis.__wi06Urls = { active, made, revoked }; });
  teacher = await context.newPage(); teacher.setDefaultTimeout(25000);
  teacher.on("pageerror", error => errors.push(redact(error.message)));
  teacher.on("request", request => { const path = new URL(request.url()).pathname; if (path.startsWith("/api/interval-evidence/") || path.includes("/evidence")) evidenceRequests.push(path); });
  await teacher.goto(origin); await teacher.getByLabel("아이디", { exact: true }).fill("teacher.login"); await teacher.getByLabel("비밀번호", { exact: true }).fill(password); await teacher.getByRole("button", { name: "로그인", exact: true }).click();
  const observations = teacher.getByRole("region", { name: "교사 관찰 조회", exact: true });
  const daily = teacher.getByRole("region", { name: "교사 일일 보고", exact: true });
  const obsImage = observations.getByRole("img", { name: "선정된 관찰 근거 사진", exact: true });
  const dailyDetail = daily.getByRole("region", { name: "학생 보고", exact: true });
  const dailyImage = dailyDetail.getByRole("img", { name: "선정된 관찰 근거 사진", exact: true });
  const decoded = async locator => { await locator.waitFor(); await locator.evaluate(img => img.decode()); assert.deepEqual(await locator.evaluate(img => [img.naturalWidth, img.naturalHeight]), [32, 24]); return locator.getAttribute("src"); };
  const openObservedStudent = async () => { await observations.getByRole("button", { name: "Student", exact: true }).click(); await observations.getByRole("article", { name: "Student 관찰 상세", exact: true }).waitFor(); };
  const assertRevoked = async url => { await teacher.waitForFunction(url => globalThis.__wi06Urls.revoked.includes(url) && !globalThis.__wi06Urls.active.has(url), url); };
  await writeFile(resolve(output, "initial-observation-labels.json"), JSON.stringify(await observations.locator("label").allTextContents()));
  await observations.getByRole("combobox", { name: /^관찰 학습관/ }).selectOption("facility"); await observations.getByLabel("관찰 운영일", { exact: true }).fill(fixture.day); await openObservedStudent();
  await observations.getByRole("region", { name: "최근 30분 관찰", exact: true }).getByText(/실시간 현재 상태가 아닙니다/).waitFor();
  assert.match(await observations.innerText(), /15분 기본 시간축/); assert.match(await observations.innerText(), /마지막 촬영/); assert.match(await observations.innerText(), /마지막 구간 수신/); assert.doesNotMatch(await observations.innerText(), /60분/);
  const initialDetail = await list(observationRoot + "/students/student?queryVersion=1"); assert.equal(initialDetail.status, 200); assert.equal(initialDetail.body.observation.recent.status, "available"); assert.equal(initialDetail.body.observation.focusValue, null); assert.deepEqual(initialDetail.body.observation.recent.receipt, fixture.recentReceipt); assert.equal(initialDetail.body.observation.recent.sourceStale, false);
  await observations.getByText(/^현재 서버에서 조회할 수 있는 선정 사진이 없습니다/).waitFor(); assert.deepEqual((await list(preRoot)).body.refs, []);
  await daily.getByLabel("운영일", { exact: true }).fill(fixture.day); await daily.getByRole("button", { name: "보고 조회", exact: true }).click(); await daily.getByRole("button", { name: /^Student · 발행본 1 · 15분 구간 자료/ }).click();
  await dailyDetail.getByRole("heading", { name: "Student · 학생 발행본 1", exact: true }).waitFor(); await dailyDetail.getByText(/^현재 서버에서 조회할 수 있는 선정 사진이 없습니다/).waitFor();
  await dailyDetail.getByText("이 학생 발행본은 미확인입니다.", { exact: true }).waitFor(); const [confirmed] = await Promise.all([teacher.waitForResponse(response => response.url().endsWith("/confirmation") && response.request().method() === "POST"), dailyDetail.getByRole("button", { name: "이 발행본 확인", exact: true }).click()]); assert.equal(confirmed.status(), 200); const originalConfirmation = (await confirmed.json()).confirmation;
  checks.push("actual App teacher observation beans/registry source, named roster, received15-minute axis and actual recent30 ACK coexist with original daily report/confirmation while both photo sets are empty");
  const studentContext = await browser.newContext();
  await studentContext.addCookies(sessionCookies.map(cookie => ({ ...cookie, url: origin, sameSite: "Lax" })));
  student = await studentContext.newPage(); student.setDefaultTimeout(25000);
  student.on("pageerror", error => errors.push(redact(error.message)));
  await student.goto(origin + "/__wi06-native-modules");
  await student.evaluate(async source => {
    const expect = (valid, code) => { if (!valid) throw new Error(code); };
    const { openLocalPhotoIndex } = await import("/lib/capture/indexed-db.ts");
    const { createLocalPhotoStore } = await import("/lib/capture/photo-store.ts");
    const { createBrowserCaptureLocks } = await import("/lib/capture/browser-locks.ts");
    const { openStudyDetailStore } = await import("/src/capture/study-detail-store.ts");
    const { StudyIntervalOutbox } = await import("/src/capture/study-interval-outbox.ts");
    const { createStudyIntervalTransport } = await import("/src/capture/study-interval-transport.ts");
    const { openIntervalEvidenceJournal } = await import("/src/capture/interval-evidence-store.ts");
    const { createIntervalEvidenceTransport } = await import("/src/capture/interval-evidence-transport.ts");
    const { IntervalEvidenceCoordinator } = await import("/src/capture/interval-evidence-coordinator.ts");
    const { AcknowledgedIntervalPhotoPass } = await import("/src/capture/study-interval-evidence-pass.ts");
    const owner = { accountId: "student", facilityId: source.batch.scope.facilityId, studentId: source.batch.scope.studentId, deviceId: source.batch.scope.deviceId };
    const captureOwner = { facilityId: owner.facilityId, studentId: owner.studentId, deviceId: owner.deviceId };
    const grant = { owner, epoch: "genuine-fixture-login" }, names = { index: "wi06-native-photos", details: "wi06-native-details", journal: "wi06-native-journal" };
    let base = Date.now() + source.clockOffsetMs, anchor = performance.now(); const now = () => Math.floor(base + performance.now() - anchor);
    const clock = { now }, locks = createBrowserCaptureLocks(), storageRoot = await navigator.storage.getDirectory();
    const directory = await storageRoot.getDirectoryHandle("wi06-native-synthetic", { create: true });
    expect(await directory.queryPermission({ mode: "readwrite" }) === "granted", "native_opfs_permission");
    const stats = { reads: 0, uploads: 0, lostResponses: 0, selects: 0, receipts: 0, releases: 0 }, phases = [];
    let details, outbox, journal, index, photos, coordinator, pass, lose = true;
    const productionFetch = async (path, init) => {
      const response = await fetch(path, init);
      if (path.endsWith("/select")) stats.selects++; if (path.endsWith("/receipt")) stats.receipts++; if (path.endsWith("/release")) stats.releases++;
      if (path.endsWith("/content")) { stats.uploads++; expect(response.status === 200, "actual_upload_failed"); if (lose) { lose = false; stats.lostResponses++; await response.arrayBuffer(); throw new TypeError("explicit_test_dropped_successful_upload_response"); } }
      return response;
    };
    const transport = createIntervalEvidenceTransport({ fetch: productionFetch });
    const summaryTransport = createStudyIntervalTransport();
    const policy = { maxRecords: 20, maxPayloadBytes: 2000000, maxAttempts: 5, retryDelayMs: 1000, entryTtlMs: 86400000, ackRetentionMs: 86400000, leaseMs: 60000 };
    const open = async () => {
      index = await openLocalPhotoIndex({ name: names.index }); details = await openStudyDetailStore({ name: names.details, clock }); outbox = new StudyIntervalOutbox(details, clock, policy);
      journal = await openIntervalEvidenceJournal(indexedDB, names.journal);
      await index.rememberFolder({ folderId: "native-folder", owner: captureOwner, handle: directory });
      photos = createLocalPhotoStore({ index, locks, clock, currentOwner: () => captureOwner, authorizeRequest: async () => false,
        authorizeSelection: selection => coordinator.authorizeSelection(selection), freeBytes: async () => null });
      coordinator = new IntervalEvidenceCoordinator({ transport, journal, photos: { read(...args) { stats.reads++; return photos.read(...args); } }, currentGrant: () => grant, online: () => true, now });
      pass = new AcknowledgedIntervalPhotoPass({ coordinator, acknowledged: () => outbox.list(owner), currentGrant: () => grant, folderReady: async () => await directory.queryPermission({ mode: "readwrite" }) === "granted", now, retryMs: 1000, closeJournal: () => journal.close(), publish: value => phases.push(value) });
    };
    const close = async () => { await pass.close(); details.close(); index.close(); };
    const acknowledge = async input => {
      base = Math.max(now(), Date.now() + input.clockOffsetMs); anchor = performance.now();
      await outbox.enqueue(owner, { schemaVersion: 1, batch: input.batch, recentState: null }, now());
      const claimed = await outbox.claim(owner, "native-summary-lease"); expect(claimed !== null, "native_summary_claim");
      const result = await summaryTransport.sync(claimed.entry.submission, new AbortController().signal);
      expect(result.batch.status === "duplicate" && result.recentState.status === "not_provided", "genuine_summary_result"); expect(await outbox.settle(claimed, result), "native_summary_settle");
      return result.batch.receipt;
    };
    const save = async input => {
      const bytes = Uint8Array.from(atob(input.base64), c => c.charCodeAt(0)), candidate = input.batch.candidates[0];
      const result = await photos.save({ capture: input.capture, evidenceId: candidate.evidenceId, captureTimeTrust: "verified", bytes, mimeType: "image/jpeg", folderId: "native-folder",
        policy: { version: "native-photo-fixture-v1", retentionDays: 7, maxLocalImageBytes: 4096, minFreeBytes: 0, maxTransferGraceMs: 5000 } });
      expect(result.status === "stored", `native_photo_save_${result.reason ?? "unknown"}`); return result.ref;
    };
    const receipts = async () => (await outbox.list(owner)).map(row => ({ batchId: row.entry.submission.batch.batchId, state: row.entry.state, receipt: row.entry.batchReceipt, recentReceipt: row.entry.recentReceipt }));
    await open();
    const receipt = await acknowledge(source), before = JSON.stringify(await receipts());
    const missing = await coordinator.afterAcknowledged(source.batch, { status: "accepted", receipt });
    expect(missing[0]?.status === "unavailable" && missing[0]?.reason === "missing", "missing_photo_independent"); expect(before === JSON.stringify(await receipts()), "missing_photo_changed_summary_ack");
    await save(source);
    const lost = await coordinator.afterAcknowledged(source.batch, { status: "accepted", receipt });
    expect(lost[0]?.status !== "stored" && stats.uploads === 1 && stats.lostResponses === 1, `lost_ack_fixture_${JSON.stringify({ lost, stats })}`); expect((await journal.pending(owner.accountId, captureOwner)).length === 1, "native_pending_durable");
    const beforeRecovery = { ...stats }; await close(); await open();
    expect(before === JSON.stringify(await receipts()), "reopened_summary_ack_changed"); await pass.request(true);
    expect(stats.uploads === beforeRecovery.uploads && stats.reads === beforeRecovery.reads, "recovery_reopened_or_uploaded_file"); expect((await journal.pending(owner.accountId, captureOwner)).length === 0, "receipt_recovery_pending"); expect(phases.at(-1)?.stored === 1, "durable_photo_pass_not_stored");
    await pass.request(true); expect(stats.uploads === 1, "duplicate_photo_uploaded");
    globalThis.__wi06Native = { acknowledge, save, receipts, stats, phases, request: () => pass.request(true), close, names,
      inspect: async () => ({ stats: { ...stats }, receipts: await receipts(), local: (await index.list()).map(row => ({ state: row.ref.localState, storedAt: row.storedAt, expiresAt: row.ref.localExpiresAt, hash: row.ref.contentHash })), phase: phases.at(-1) }) };
  }, fixture.source);
  const native = await student.evaluate(() => globalThis.__wi06Native.inspect()); assert.equal(native.stats.uploads, 1); assert.equal(native.stats.lostResponses, 1); assert.deepEqual(native.receipts[0].receipt, fixture.source.summaryAck.receipt);
  const observationUrl = await decoded(obsImage), dailyUrl = await decoded(dailyImage); assert.notEqual(observationUrl, dailyUrl);
  const current = await list(preRoot), exact = await list(exactList); assert.equal(current.status, 200); assert.equal(exact.status, 200); assert.deepEqual(current.body.refs, exact.body.refs); assert.equal(current.proof, current.body.directoryVersion); assert.equal(current.body.directoryVersion, initialDetail.body.directoryVersion); assert.equal(current.body.refs[0].contentHash, fixture.source.batch.candidates[0].contentHash); assert.ok(evidenceRequests.includes(preRoot));
  await writeFile(resolve(output, "photo-ready"), "stored\n"); await waitFile("fixture-checked");
  const afterDetail = await list(observationRoot + "/students/student?queryVersion=1"); assert.deepEqual(afterDetail.body.observation.analysis, initialDetail.body.observation.analysis); assert.deepEqual(afterDetail.body.observation.recent.snapshot, initialDetail.body.observation.recent.snapshot); assert.deepEqual(afterDetail.body.observation.recent.receipt, fixture.recentReceipt);
  await teacher.screenshot({ path: resolve(output, "observation-and-daily-photo.png"), fullPage: true });
  checks.push("actual pre-report API without reportId and exact immutable daily API expose the same successful asset; normal JPEG decodes in both default shared components; photo arrival preserves analysis/recent receipt/report JSON/original confirmation");
  await observations.getByRole("button", { name: "Other", exact: true }).click(); await observations.getByRole("article", { name: "Other 관찰 상세", exact: true }).waitFor(); assert.equal(await obsImage.count(), 0); await assertRevoked(observationUrl); assert.equal(await dailyImage.getAttribute("src"), dailyUrl);
  await openObservedStudent(); const dateUrl = await decoded(obsImage); const nextDay = new Date(Date.parse(fixture.day + "T00:00:00.000Z") + 86400000).toISOString().slice(0, 10);
  await observations.getByLabel("관찰 운영일", { exact: true }).fill(nextDay); await observations.getByText("이 운영일의 관찰 조회 정책이 준비되지 않았습니다.", { exact: true }).waitFor(); assert.equal(await observations.getByRole("article").count(), 0); assert.equal(await obsImage.count(), 0); await assertRevoked(dateUrl);
  await observations.getByLabel("관찰 운영일", { exact: true }).fill(fixture.day); await openObservedStudent(); const facilityUrl = await decoded(obsImage);
  await observations.getByRole("combobox", { name: /^관찰 학습관/ }).selectOption("facility-transition"); await observations.getByText("이 운영일의 관찰 조회 정책이 준비되지 않았습니다.", { exact: true }).waitFor(); assert.equal(await observations.getByRole("article").count(), 0); assert.equal(await obsImage.count(), 0); await assertRevoked(facilityUrl); assert.equal(await dailyImage.getAttribute("src"), dailyUrl);
  await observations.getByRole("combobox", { name: /^관찰 학습관/ }).selectOption("facility"); await openObservedStudent(); await decoded(obsImage);
  const confirmationPath = `/api/reports/facility/students/student/${fixture.target.reportId}/revisions/1/confirmation`; const retained = await teacher.evaluate(async path => (await (await fetch(path)).json()).confirmation, confirmationPath); assert.deepEqual(retained, originalConfirmation);
  checks.push("student/date/facility observation transitions remove previous detail/image and revoke its old URL while the separately pinned daily report/image and original confirmation remain unchanged");
  await writeFile(resolve(output, "revoke-request"), "student\n"); await waitFile("revoke-complete"); await teacher.evaluate(() => window.dispatchEvent(new Event("focus")));
  await teacher.waitForFunction(() => !document.querySelector('.teacher-observations article') && document.querySelectorAll('img[alt="선정된 관찰 근거 사진"]').length === 0 && globalThis.__wi06Urls.active.size === 0);
  const ref = current.body.refs[0]; const denied = await teacher.evaluate(async input => { const csrf = await (await fetch("/api/auth/csrf")).json(); const result = {}; for (const [name, path] of Object.entries(input.paths)) result[name] = (await fetch(path)).status; result.confirm = (await fetch(input.confirmation, { method: "POST", headers: { [csrf.headerName]: csrf.token } })).status; result.urls = { made: globalThis.__wi06Urls.made.length, revoked: globalThis.__wi06Urls.revoked.length, active: globalThis.__wi06Urls.active.size }; return result; }, { paths: { observation: observationRoot + "/students/student?queryVersion=1", photos: preRoot, image: preRoot + `/assets/${ref.assetId}?evidenceId=${ref.evidenceId}&contentHash=${ref.contentHash}`, dailyPhotos: exactList, dailyImage: reportRoot + `/assets/${ref.assetId}?facilityRevision=1&evidenceId=${ref.evidenceId}&contentHash=${ref.contentHash}`, confirmation: confirmationPath }, confirmation: confirmationPath });
  for (const name of ["observation", "photos", "image", "dailyPhotos", "dailyImage", "confirmation", "confirm"]) assert.equal(denied[name], 403, name); assert.equal(denied.urls.active, 0); assert.equal(denied.urls.made, denied.urls.revoked);
  await observations.getByRole("combobox", { name: /^관찰 학습관/ }).selectOption("facility"); await observations.getByLabel("관찰 운영일", { exact: true }).fill(fixture.day); await observations.getByRole("button", { name: "Other", exact: true }).waitFor(); assert.equal(await observations.getByRole("button", { name: "Student", exact: true }).count(), 0); assert.equal(await observations.getByRole("article").count(), 0);
  await teacher.screenshot({ path: resolve(output, "revoked-observation-cleared.png"), fullPage: true });
  checks.push("journaled directory revocation clears observation detail, unauthorized named row, daily/photo DOM and every URL; current observation/photo/exact daily/confirmation GET and POST403");
  await student.evaluate(async () => { const native = globalThis.__wi06Native; await native.close(); for (const name of Object.values(native.names)) await new Promise((done, reject) => { const request = indexedDB.deleteDatabase(name); request.onsuccess = () => done(); request.onerror = () => reject(new Error("native_cleanup")); request.onblocked = () => reject(new Error("native_cleanup_blocked")); }); await (await navigator.storage.getDirectory()).removeEntry("wi06-native-synthetic", { recursive: true }); });
  assert.deepEqual(errors, []); Object.assign(report, { status: "pass", target: fixture.target, native, refs: current.body.refs, recentReceipt: fixture.recentReceipt, originalConfirmation, denied, evidenceRequests, errors, nativeFixtureStorageRemoved: true });
} catch (error) {
  Object.assign(report, { status: "fail", error: redact(error?.stack ?? error), errors }); process.exitCode = 1;
  if (teacher) { await teacher.screenshot({ path: resolve(output, "failed.png"), fullPage: true }).catch(() => {}); await teacher.locator("body").innerText().then(text => writeFile(resolve(output, "failed-dom.txt"), redact(text))).catch(() => {}); }
} finally { await writeFile(resolve(output, "result.json"), JSON.stringify(report, null, 2) + "\n"); await browser?.close(); await server.close(); }
