/* global document, navigator, crypto, URL, TextEncoder, indexedDB, AbortController, performance, requestAnimationFrame */
import assert from "node:assert/strict";
import { rename, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { pathToFileURL } from "node:url";

const [frontend, springPort, output] = process.argv.slice(2);
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
delete process.env.RHV_BROWSER_FIXTURE_PASSWORD;
const compareSse = process.env.RHV_LOCAL_PHOTO_RELAY_COMPARE_SSE === "1";
const eventsPath = "/api/local-photos/device/events";
const pollPath = "/api/local-photos/device/poll";

function summary(samples) {
  const ascending = [...samples].sort((a, b) => a - b);
  const middle = Math.floor(ascending.length / 2);
  return {
    samplesMs: samples,
    minMs: ascending[0],
    medianMs: ascending.length % 2 === 0
      ? (ascending[middle - 1] + ascending[middle]) / 2
      : ascending[middle],
    maxMs: ascending.at(-1),
  };
}

const vite = await createServer({
  root: frontend, configFile: resolve(frontend, "vite.config.ts"),
  cacheDir: resolve(output, "vite-cache"),
  server: { host: "127.0.0.1", port: 0, strictPort: true, hmr: false,
    proxy: { "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false } } },
});
let studentBrowser, adminBrowser;
try {
  await vite.listen(0);
  const origin = `http://127.0.0.1:${vite.httpServer.address().port}`;
  const chrome = { executablePath: process.env.RHV_CHROME_PATH, headless: true };
  studentBrowser = await chromium.launch(chrome);
  const student = await studentBrowser.newPage();
  let blockEvents = false;
  let wakeEvents = 0;
  if (compareSse) {
    await student.route(url => url.pathname === eventsPath, route => blockEvents
      ? route.fulfill({ status: 503, body: "synthetic SSE outage" }) : route.continue());
    const network = await student.context().newCDPSession(student);
    network.on("Network.eventSourceMessageReceived", message => {
      if (message.eventName === "photo-request") wakeEvents++;
    });
    await network.send("Network.enable");
  }
  const studentRequests = [];
  student.on("response", response => {
    const path = new URL(response.url()).pathname;
    if (path.startsWith("/api/")) studentRequests.push([path, response.status()]);
  });
  async function login(page, account, expectedPath) {
    await page.goto(origin);
    await page.getByLabel("아이디", { exact: true }).fill(account + ".login");
    await page.getByLabel("비밀번호", { exact: true }).fill(password);
    await page.getByRole("button", { name: "로그인", exact: true }).click();
    await page.waitForURL(url => url.pathname === expectedPath);
  }

  const streamResponse = (status, timeout = 20_000) => student.waitForResponse(response =>
    new URL(response.url()).pathname === eventsPath && response.status() === status, { timeout });
  const connection = student.waitForResponse(response =>
    /\/api\/student-devices\/[^/]+\/connect$/.test(new URL(response.url()).pathname)
      && response.request().method() === "POST" && response.ok());
  await login(student, "student", "/student");
  const connected = await (await connection).json();
  const deviceId = connected.deviceId;
  assert.ok(deviceId);
  const firstStream = compareSse ? streamResponse(200) : null;
  await student.getByRole("link", { name: /학습하기/ }).click();
  await student.waitForURL("**/student/study");
  try {
    await student.getByText(/학습 기기 연결됨/).waitFor();
    await firstStream;
  } catch (error) {
    await writeFile(resolve(output, "student-diagnostics.json"), JSON.stringify({
      url: student.url(), body: await student.locator("body").innerText(), requests: studentRequests,
    }, null, 2));
    throw error;
  }

  const photo = await student.evaluate(async deviceId => {
    const { openLocalPhotoIndex } = await import("/lib/capture/indexed-db.ts");
    const { createLocalPhotoStore } = await import("/lib/capture/photo-store.ts");
    const { createBrowserCaptureLocks } = await import("/lib/capture/browser-locks.ts");
    const owner = { facilityId: "facility", studentId: "student", deviceId };
    const digest = async bytes => Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)),
      byte => byte.toString(16).padStart(2, "0")).join("");
    const name = "rhv-photos-v1-" + await digest(new TextEncoder().encode(JSON.stringify(["student", "facility", "student", deviceId])));
    const canvas = document.createElement("canvas");
    canvas.width = 240;
    canvas.height = 128;
    const ctx = canvas.getContext("2d");
    ctx.fillStyle = "#23796b";
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.fillStyle = "#ffffff";
    ctx.font = "22px sans-serif";
    ctx.fillText("Synthetic capture", 22, 70);
    const image = await new Promise(resolve => canvas.toBlob(resolve, "image/jpeg"));
    const bytes = new Uint8Array(await image.arrayBuffer());
    const contentHash = await digest(bytes);
    const capturedAt = new Date(Date.now() - 86_400_000).toISOString();
    const folderId = "synthetic-browser-folder";
    // An isolated Chrome origin-private folder supplies only a synthetic file to the real photo index.
    const directory = await navigator.storage.getDirectory();
    const handle = await directory.getDirectoryHandle(folderId, { create: true });
    const index = await openLocalPhotoIndex({ name });
    try {
      await index.rememberFolder({ folderId, owner, handle });
      const store = createLocalPhotoStore({ index, locks: createBrowserCaptureLocks(), clock: { now: Date.now },
        currentOwner: () => owner, authorizeRequest: async () => false, freeBytes: async () => null });
      const evidenceId = "browser-evidence";
      const snapshot = { capture: {
        schemaVersion: 1, ...owner, sessionId: "session-browser-alert", captureId: "browser-capture",
        captureSequence: 1, capturedAt, captureStreamId: "fixture-stream", capturePurpose: "study_analysis",
        samplingPolicyVersion: "fixture-capture", analysisScheduleVersion: "fixture-analysis", analysisSlotId: "slot-0",
        analysisEligibility: "eligible", clockSyncId: null, clockUncertaintyMs: null,
        targetScope: "assigned_study_place", imageRef: { evidenceId, contentHash },
      }, evidenceId, captureTimeTrust: "unverified", bytes, mimeType: "image/jpeg", folderId,
      policy: { version: "fixture-retention", retentionDays: 7, maxLocalImageBytes: 100_000,
        minFreeBytes: 0, maxTransferGraceMs: 0 } };
      const saved = await store.save(snapshot);
      const liveEvidence = "browser-live-evidence";
      const liveTime = new Date().toISOString();
      const live = await store.save({ ...snapshot, evidenceId: liveEvidence, capture: {
        ...snapshot.capture, sessionId: "session-browser-live", captureId: "browser-live",
        captureSequence: 2, capturedAt: liveTime, analysisSlotId: "slot-1",
        imageRef: { evidenceId: liveEvidence, contentHash },
      } });
      if (live.status !== "stored") throw new Error("Live fixture not saved: " + live.reason);
      if (saved.status !== "stored") throw new Error("Synthetic file not saved: " + saved.reason);
      const priorRow = await index.get(evidenceId);
      const priorName = name + "-v1-fixture";
      await new Promise((resolve, reject) => {
        const pending = indexedDB.open(priorName, 1);
        pending.onupgradeneeded = () => {
          const photos = pending.result.createObjectStore("photos", {keyPath: "ref.evidenceId"});
          photos.createIndex("folder_file", ["folderId", "fileName"], {unique: true});
          photos.createIndex("capture_binding", ["ref.facilityId", "ref.studentId", "ref.deviceId", "ref.captureId"], {unique: true});
          photos.add(priorRow);
          const folders = pending.result.createObjectStore("folders", {keyPath: "folderId"});
          folders.add({folderId, owner, handle});
        };
        pending.onerror = () => reject(pending.error);
        pending.onsuccess = () => { pending.result.close(); resolve(); };
      });
      const upgraded = await openLocalPhotoIndex({name: priorName});
      try {
        const timeWindow = {sessionId: "session-browser-alert", start: capturedAt,
          end: new Date(Date.parse(capturedAt) + 1000).toISOString(), at: capturedAt};
        const migrated = createLocalPhotoStore({index: upgraded, locks: createBrowserCaptureLocks(), clock: {now: Date.now},
          currentOwner: () => owner, authorizeRequest: async () => false, freeBytes: async () => null});
        let returnedHash;
        const read = await migrated.readRelay({...owner, requestId: "range-browser", expiresAt: timeWindow.end, window: timeWindow},
          async (selected, meta) => {
            if (meta?.capturedAt !== capturedAt) throw new Error("Wrong capture timestamp");
            returnedHash = await digest(selected);
          }, new AbortController().signal);
        if (read.status !== "consumed" || returnedHash !== contentHash) throw new Error("Migrated time index did not find original");
        const excluded = await upgraded.range(owner, timeWindow.sessionId,
          new Date(Date.parse(capturedAt) - 1000).toISOString(), capturedAt);
        if (excluded.length !== 0) throw new Error("Range included an exclusive boundary");
      } finally { upgraded.close(); }
      return { deviceId, capturedAt, contentHash, byteSize: bytes.length };
    } finally { index.close(); }
  }, deviceId);
  await writeFile(resolve(output, "ready.tmp"), JSON.stringify(photo));
  await rename(resolve(output, "ready.tmp"), resolve(output, "ready.json"));

  const uploads = [];
  student.on("request", request => {
    if (new URL(request.url()).pathname.startsWith("/api/local-photos/device/") && request.url().endsWith("/image"))
      uploads.push({ contentType: request.headers()["content-type"], length: request.postDataBuffer()?.length });
  });

  adminBrowser = await chromium.launch(chrome);
  const admin = await adminBrowser.newPage();
  await login(admin, "admin", "/supervisor");
  await admin.goto(origin + "/supervisor/alerts");
  await admin.getByRole("button", { name: /Student.*근거 사진 1장/ }).last().click();
  const row = admin.locator("li").filter({ hasText: "browser-capture" });
  await row.getByRole("button", { name: "사진 열기", exact: true }).click();
  const image = row.getByRole("img", { name: "학생 촬영 단말의 선택한 근거 사진" });
  await image.waitFor({ timeout: 22_000 });
  const rendered = await image.evaluate(async htmlImage => {
    await htmlImage.decode();
    const blob = await fetch(htmlImage.src).then(response => response.blob());
    const hash = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", await blob.arrayBuffer())),
      byte => byte.toString(16).padStart(2, "0")).join("");
    return { src: htmlImage.src, hash, width: htmlImage.naturalWidth };
  });
  assert.equal(rendered.hash, photo.contentHash);
  assert.equal(rendered.width, 240);
  assert.match(rendered.src, /^blob:/);
  assert.deepEqual(uploads, [{ contentType: "image/jpeg", length: photo.byteSize }]);
  await row.getByRole("button", { name: "사진 닫기", exact: true }).click();
  assert.equal(await image.count(), 0);
  assert.equal(await admin.evaluate(url => fetch(url).then(() => true, () => false), rendered.src), false);
  await admin.goto(origin + "/supervisor/monitoring");
  const panel = admin.getByRole("region", { name: "Student", exact: true });
  const liveImage = panel.getByRole("img", { name: "학생 단말에서 가져온 최근 사진" });
  await liveImage.waitFor({ timeout: 22_000 });
  const liveHash = await liveImage.evaluate(async element => {
    const bytes = await fetch(element.src).then(response => response.arrayBuffer());
    return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), byte => byte.toString(16).padStart(2, "0")).join("");
  });
  assert.equal(liveHash, photo.contentHash);
  assert.equal(uploads.length, 2, "initial live photo is shared between tile and detail");
  const manual = admin.waitForResponse(response => new URL(response.url()).pathname.endsWith("/view") && response.ok());
  await panel.getByRole("button", { name: "사진 요청", exact: true }).click();
  await manual;
  assert.equal(uploads.length, 3);
  let latencyComparison;
  if (compareSse) {
    await admin.goto(origin + "/supervisor/alerts");
    await admin.getByRole("button", { name: /Student.*근거 사진 1장/ }).last().click();

    async function measure(offset, expectWake, label) {
      // Match elapsed time since the last no-work poll for the two notification modes.
      await student.waitForResponse(response =>
        new URL(response.url()).pathname === pollPath && response.status() === 204, { timeout: 15_000 });
      await delay(offset);
      const previousWakes = wakeEvents;
      const previousUploads = uploads.length;
      const open = row.getByRole("button", { name: "사진 열기", exact: true });
      await open.evaluate(button => {
        button.addEventListener("click", () => {
          button.closest("li").dataset.fixtureClickAt = String(performance.now());
        }, { once: true });
      });
      await open.click();
      await image.waitFor({ timeout: 22_000 });
      const shown = await image.evaluate(async element => {
        await element.decode();
        await new Promise(requestAnimationFrame);
        const visibleMs = Math.round(performance.now() - Number(element.closest("li").dataset.fixtureClickAt));
        const bytes = await fetch(element.src).then(response => response.arrayBuffer());
        const hash = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)),
          byte => byte.toString(16).padStart(2, "0")).join("");
        return { visibleMs, hash, width: element.naturalWidth };
      });
      assert.ok(Number.isFinite(shown.visibleMs) && shown.visibleMs >= 0);
      assert.equal(shown.hash, photo.contentHash, "same original JPEG reaches the administrator");
      assert.equal(shown.width, 240);
      assert.equal(uploads.length, previousUploads + 1, "exactly one upload per selection");
      if (expectWake) assert.ok(wakeEvents > previousWakes, "request reached the student via SSE");
      else assert.equal(wakeEvents, previousWakes, "SSE was unavailable during the polling sample");
      await row.getByRole("button", { name: "사진 닫기", exact: true }).click();
      console.log(JSON.stringify({ label, offsetMs: offset, clickToImageMs: shown.visibleMs }));
      return shown.visibleMs;
    }

    const offsetsMs = [350, 2_750, 5_500, 1_250, 6_400, 4_000];
    const sse = [];
    for (const offset of offsetsMs) sse.push(await measure(offset, true, "sse"));
    const rejectedStream = streamResponse(503, 55_000);
    blockEvents = true;
    // The current stream ages out before the test rejects the next connection.
    // Keep the same student workspace and device binding through the outage.
    await rejectedStream;
    const polling = [];
    for (const offset of offsetsMs) polling.push(await measure(offset, false, "polling"));
    const recoveredStream = streamResponse(200);
    blockEvents = false;
    // The loaded student workspace reconnects on its own after the route is restored.
    await recoveredStream;
    const recoveredMs = await measure(offsetsMs[0], true, "sse-recovered");
    latencyComparison = {
      unit: "ms",
      metric: "admin DOM click to decoded image and next animation frame",
      pairedOffsetsAfterIdlePollMs: offsetsMs,
      sse: summary(sse),
      polling: summary(polling),
      sseRecoveredMs: recoveredMs,
    };
    assert.ok(latencyComparison.sse.medianMs < latencyComparison.polling.medianMs,
      "SSE should improve the single-photo median over polling");
  }
  await writeFile(resolve(output, "browser-result.json"), JSON.stringify({
    status: "pass", originalMime: "image/jpeg", exactBytes: photo.byteSize, renderedWidth: rendered.width,
    originalStorage: "isolated Chrome origin-private directory with IndexedDB handle", browserContexts: 2,
    server: "real Spring Boot / MySQL fixture", console: ["/supervisor/alerts", "/supervisor/monitoring"], previousDayAlert: true,
    blobRevokedOnClose: true, migratedV1TimeIndexExactBytes: true, automaticLivePhoto: true, manualLivePhoto: true,
    ...(latencyComparison ? { latencyComparison } : {}),
  }, null, 2));
} finally {
  await adminBrowser?.close();
  await studentBrowser?.close();
  await vite.close();
}
