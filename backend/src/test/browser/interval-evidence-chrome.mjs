/* global URL, performance, navigator, indexedDB, AbortController, atob, window, Event, document */
// These browser identifiers are evaluated inside native Chrome callbacks.
import assert from "node:assert/strict";
import { access, mkdir, readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { setTimeout as delay } from "node:timers/promises";

// Opt-in test only. JUnit owns genuine live Spring/MySQL intake, historical roster and publication.
// Teacher uses the actual App. Student uses real production modules on an explicit fixture page:
// synthetic JPEG/compact samples + native OPFS/IDB, with no OS picker/camera/model accuracy claim.
const [frontend, springPort, output] = process.argv.slice(2);
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
const sessionCookies = JSON.parse(process.env.RHV_BROWSER_FIXTURE_COOKIES ?? "null");
delete process.env.RHV_BROWSER_FIXTURE_COOKIES;
assert.ok(password && Array.isArray(sessionCookies) && sessionCookies.length);
assert.ok(process.env.RHV_PLAYWRIGHT_MODULE && process.env.RHV_CHROME_PATH);
const redact = value => sessionCookies.reduce((text, cookie) => text.replaceAll(cookie.value, "[session-redacted]"), String(value).replaceAll(password, "[password-redacted]"));
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
await mkdir(output, { recursive: true });
const fixture = JSON.parse(await readFile(resolve(output, "fixture.json"), "utf8"));
const origin = "http://127.0.0.1:39945";
const server = await createServer({ mode: "legacy-photo-transfer-test", root: frontend, configFile: resolve(frontend, "vite.config.ts"), cacheDir: resolve(output, "vite-cache"),
  plugins: [{ name: "wi05-native-module-fixture", configureServer(vite) {
    vite.middlewares.use("/__wi05-native-modules", (_request, response) => { response.setHeader("Content-Type", "text/html"); response.end("<!doctype html><title>Explicit native module fixture</title><p>Production modules, synthetic input; no StudentWorkspace/camera/picker claim.</p>"); });
  } }], server: { host: "127.0.0.1", port: 39945, strictPort: true, hmr: false,
    proxy: { "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false } } } });
let browser, teacher, student;
const errors = [], checks = [];
const report = { status: "running", browser: "native Google Chrome", teacherApp: "frontend/src/App.tsx", checks,
  limits: ["Synthetic valid32x24 JPEGs and explicit compact observations; no camera or behavior/model accuracy claim", "Student production outbox/photo pass/coordinator/transport/native IDB and OPFS are exercised on a test module page; StudentWorkspace/canonical producer hook and OS folder picker remain separate integration work", "Basic summary ACK is actual and durable; recentState is explicitly not_provided in this fixture"] };
const exists = async file => { try { await access(resolve(output, file)); return true; } catch { return false; } };
const waitFile = async file => { const deadline = Date.now() + 45000; while (!await exists(file)) { assert.ok(Date.now() < deadline, `fixture control timeout: ${file}`); await delay(50); } };
const readControl = async file => { await waitFile(file); return JSON.parse(await readFile(resolve(output, file), "utf8")); };
const listPath = target => `/api/reports/${target.facilityId}/${target.serviceDate}/students/${target.studentId}/${target.reportId}/revisions/${target.revision}/evidence?facilityRevision=${target.facilityRevision}`;
const assetPath = (target, ref) => listPath(target).split("?")[0] + `/assets/${ref.assetId}?facilityRevision=${target.facilityRevision}&evidenceId=${ref.evidenceId}&contentHash=${ref.contentHash}`;
const metadata = async target => teacher.evaluate(async path => { const r = await fetch(path); return { status: r.status, proof: r.headers.get("X-RHV-Directory-Version"), body: await r.json() }; }, listPath(target));
try {
  await server.listen();
  browser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true });
  const teacherContext = await browser.newContext({ viewport: { width: 1440, height: 1100 } });
  await teacherContext.addInitScript(() => {
    const active = new Set(), made = [], revoked = [];
    const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL);
    URL.createObjectURL = blob => { const url = create(blob); made.push(url); active.add(url); return url; };
    URL.revokeObjectURL = url => { revoked.push(url); active.delete(url); return revoke(url); };
    globalThis.__wi05Urls = { active, made, revoked };
  });
  teacher = await teacherContext.newPage(); teacher.setDefaultTimeout(25000);
  teacher.on("pageerror", error => errors.push(redact(error.message)));
  await teacher.goto(origin);
  await teacher.getByLabel("아이디", { exact: true }).fill("teacher.login");
  await teacher.getByLabel("비밀번호", { exact: true }).fill(password);
  await teacher.getByRole("button", { name: "로그인", exact: true }).click();
  const daily = teacher.getByRole("region", { name: "교사 일일 보고", exact: true });
  await daily.getByLabel("운영일", { exact: true }).fill(fixture.day);
  await daily.getByRole("button", { name: "보고 조회", exact: true }).click();
  const detail = daily.getByRole("region", { name: "학생 보고", exact: true });
  const photos = detail.getByRole("region", { name: "선정 근거 사진", exact: true });
  const image = photos.getByRole("img", { name: "선정된 관찰 근거 사진", exact: true });
  const select = async revision => {
    await daily.getByRole("button", { name: new RegExp(`^Student · 발행본 ${revision} · 15분 구간 자료`) }).click();
    await detail.getByRole("heading", { name: `Student · 학생 발행본 ${revision}`, exact: true }).waitFor();
  };
  const decoded = async () => { await image.waitFor(); await image.evaluate(img => img.decode()); assert.deepEqual(await image.evaluate(img => [img.naturalWidth, img.naturalHeight]), [32, 24]); return image.getAttribute("src"); };
  await select(1);
  await photos.getByText(/^현재 서버에서 조회할 수 있는 선정 사진이 없습니다/).waitFor();
  assert.deepEqual((await metadata(fixture.targetA)).body.refs, []);
  await detail.getByText("이 학생 발행본은 미확인입니다.", { exact: true }).waitFor();
  const [confirmed] = await Promise.all([teacher.waitForResponse(r => r.url().endsWith("/confirmation") && r.request().method() === "POST"), detail.getByRole("button", { name: "이 발행본 확인", exact: true }).click()]);
  assert.equal(confirmed.status(), 200); const firstConfirmation = (await confirmed.json()).confirmation;
  await detail.getByText(/내 확인 완료/).waitFor();
  checks.push("actual teacher App login/index/exact detail, empty photos and genuine first confirmation before image delivery");

  const studentContext = await browser.newContext();
  await studentContext.addCookies(sessionCookies.map(cookie => ({ ...cookie, url: origin, sameSite: "Lax" })));
  student = await studentContext.newPage(); student.setDefaultTimeout(25000);
  student.on("pageerror", error => errors.push(redact(error.message)));
  await student.goto(origin + "/__wi05-native-modules");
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
    const grant = { owner, epoch: "genuine-fixture-login" }, names = { index: "wi05-native-photos", details: "wi05-native-details", journal: "wi05-native-journal" };
    let base = Date.now() + source.clockOffsetMs, anchor = performance.now(); const now = () => Math.floor(base + performance.now() - anchor);
    const clock = { now }, locks = createBrowserCaptureLocks(), storageRoot = await navigator.storage.getDirectory();
    const directory = await storageRoot.getDirectoryHandle("wi05-native-synthetic", { create: true });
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
    globalThis.__wi05Native = { acknowledge, save, receipts, stats, phases, request: () => pass.request(true), close, names,
      inspect: async () => ({ stats: { ...stats }, receipts: await receipts(), local: (await index.list()).map(row => ({ state: row.ref.localState, storedAt: row.storedAt, expiresAt: row.ref.localExpiresAt, hash: row.ref.contentHash })), phase: phases.at(-1) }) };
  }, fixture.sourceA);
  const firstNative = await student.evaluate(() => globalThis.__wi05Native.inspect());
  assert.deepEqual(firstNative.receipts[0].receipt, fixture.sourceA.summaryAck.receipt); assert.equal(firstNative.stats.uploads, 1); assert.equal(firstNative.stats.lostResponses, 1); assert.equal(firstNative.receipts[0].state, "acknowledged"); assert.equal(firstNative.receipts[0].recentReceipt, null);
  checks.push("actual summary sync duplicate settles native IndexedDB ACK; missing local photo leaves it unchanged; native OPFS exact selection/upload loses one real200 response then reopened native journal/photo pass recovers original receipt without file reread/reupload");
  const urlA = await decoded(); const firstList = await metadata(fixture.targetA); assert.equal(firstList.status, 200); assert.deepEqual(firstList.body.target, fixture.targetA); assert.equal(firstList.proof, firstList.body.directoryVersion); assert.equal(firstList.body.refs[0].contentHash, fixture.sourceA.batch.candidates[0].contentHash);
  await teacher.screenshot({ path: resolve(output, "late-photo-a.png"), fullPage: true });
  await writeFile(resolve(output, "asset-a-stored"), "stored\n");
  const sourceB = await readControl("source-b.json");
  const secondNative = await student.evaluate(async input => { const native = globalThis.__wi05Native; await native.acknowledge(input); await native.save(input); await native.request(); await native.request(); return native.inspect(); }, sourceB);
  assert.equal(secondNative.stats.uploads, 2); assert.equal(secondNative.local.length, 2); assert.equal(secondNative.receipts.length, 2); assert.ok(secondNative.receipts.every(r => r.state === "acknowledged")); assert.deepEqual(secondNative.receipts.find(r => r.batchId === fixture.sourceA.batch.batchId).receipt, firstNative.receipts[0].receipt);
  const stillOld = await metadata(fixture.targetA); assert.deepEqual(stillOld.body.refs, firstList.body.refs); assert.equal(await image.getAttribute("src"), urlA);
  await writeFile(resolve(output, "asset-b-stored"), "stored\n");
  const { targetB } = await readControl("second-published.json");
  await daily.getByRole("button", { name: "최신 발행본 조회", exact: true }).click(); await select(2); await decoded();
  const nextList = await metadata(targetB); assert.equal(nextList.status, 200); assert.deepEqual(nextList.body.target, targetB); assert.equal(nextList.body.refs.length, 1); assert.equal(nextList.body.refs[0].contentHash, sourceB.batch.candidates[0].contentHash); assert.notEqual(nextList.body.refs[0].assetId, firstList.body.refs[0].assetId);
  const wrongPhotos = await teacher.evaluate(async paths => Promise.all(paths.map(async path => (await fetch(path)).status)), [assetPath(targetB, firstList.body.refs[0]), assetPath(fixture.targetA, nextList.body.refs[0])]); assert.deepEqual(wrongPhotos, [404, 404]);
  await teacher.screenshot({ path: resolve(output, "new-target-b.png"), fullPage: true });
  await detail.getByRole("button", { name: "이전 학생 발행본 보기", exact: true }).click(); await detail.getByRole("heading", { name: "Student · 학생 발행본 1", exact: true }).waitFor(); await decoded(); await detail.getByText(/내 확인 완료/).waitFor();
  const confirmationPath = `/api/reports/facility/students/student/${fixture.targetA.reportId}/revisions/1/confirmation`;
  const currentConfirmation = await teacher.evaluate(async path => (await (await fetch(path)).json()).confirmation, confirmationPath); assert.deepEqual(currentConfirmation, firstConfirmation);
  assert.deepEqual((await metadata(fixture.targetA)).body.refs, firstList.body.refs);
  await teacher.screenshot({ path: resolve(output, "old-target-a.png"), fullPage: true });
  checks.push("late valid JPEG decodes in actual SelectedIntervalEvidence; changed02 exact target rendersB, previous immutable target rendersA; cross-source requests404 and original confirmation unchanged");
  const beforeRevoke = await image.getAttribute("src"); assert.match(beforeRevoke, /^blob:/);
  await writeFile(resolve(output, "revoke-request"), "student\n"); await waitFile("revoke-complete");
  await teacher.evaluate(() => window.dispatchEvent(new Event("focus")));
  await teacher.waitForFunction(() => document.querySelectorAll('img[alt="선정된 관찰 근거 사진"]').length === 0 && globalThis.__wi05Urls.active.size === 0);
  assert.equal(await detail.getByRole("heading", { name: /^Student · 학생 발행본/ }).count(), 0);
  assert.equal(await daily.getByRole("button", { name: /^Student · 발행본/ }).count(), 0);
  const denied = await teacher.evaluate(async input => { const csrf = await (await fetch("/api/auth/csrf")).json(); return { list: (await fetch(input.list)).status, image: (await fetch(input.image)).status, confirmation: (await fetch(input.confirmation)).status, confirm: (await fetch(input.confirmation, { method: "POST", headers: { "X-CSRF-TOKEN": csrf.token } })).status, oldBlobReadable: await fetch(input.blob).then(() => true, () => false), urls: { made: globalThis.__wi05Urls.made.length, revoked: globalThis.__wi05Urls.revoked.length, active: globalThis.__wi05Urls.active.size } }; }, { list: listPath(fixture.targetA), image: assetPath(fixture.targetA, firstList.body.refs[0]), confirmation: confirmationPath, blob: beforeRevoke });
  assert.deepEqual({ list: denied.list, image: denied.image, confirmation: denied.confirmation, confirm: denied.confirm }, { list: 403, image: 403, confirmation: 403, confirm: 403 }); assert.equal(denied.oldBlobReadable, false); assert.equal(denied.urls.active, 0); assert.equal(denied.urls.made, denied.urls.revoked);
  await teacher.screenshot({ path: resolve(output, "revoked-cleared.png"), fullPage: true });
  checks.push("journaled current assignment revocation removes actual report/photo DOM and revokes every blob URL; prior blob becomes unreadable and exact API list/image/confirmation GET/POST403");
  await student.evaluate(async () => { const native = globalThis.__wi05Native; await native.close(); for (const name of Object.values(native.names)) await new Promise((done, reject) => { const request = indexedDB.deleteDatabase(name); request.onsuccess = () => done(); request.onerror = () => reject(new Error("native_fixture_cleanup")); request.onblocked = () => reject(new Error("native_fixture_cleanup_blocked")); }); await (await navigator.storage.getDirectory()).removeEntry("wi05-native-synthetic", { recursive: true }); });
  assert.deepEqual(errors, []);
  Object.assign(report, { status: "pass", targetA: fixture.targetA, targetB, firstConfirmation, firstNative, secondNative, firstRefs: firstList.body.refs, secondRefs: nextList.body.refs, denied, errors, nativeFixtureStorageRemoved: true });
} catch (error) {
  Object.assign(report, { status: "fail", error: redact(error?.stack ?? error), errors }); process.exitCode = 1;
  if (teacher) { await teacher.screenshot({ path: resolve(output, "failed.png"), fullPage: true }).catch(() => {}); await writeFile(resolve(output, "failed-dom.txt"), redact(await teacher.locator("body").innerText())).catch(() => {}); }
} finally {
  await writeFile(resolve(output, "result.json"), JSON.stringify(report, null, 2) + "\n"); await browser?.close(); await server.close();
}
