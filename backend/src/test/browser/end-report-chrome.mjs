/* global AbortSignal, crypto, document, navigator, setTimeout */
import assert from "node:assert/strict";
import { writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL, URL } from "node:url";

const [frontend, springPort, day, legacyDay, output] = process.argv.slice(2);
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
assert.ok(password && process.env.RHV_PLAYWRIGHT_MODULE && process.env.RHV_CHROME_PATH);
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
const server = await createServer({
  root: frontend, configFile: resolve(frontend, "vite.config.ts"), cacheDir: resolve(output, "vite-cache"),
  server: { host: "127.0.0.1", port: 0, strictPort: true, hmr: false, proxy: {
    "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false },
  } },
});
let browser, page;
const checks = [], errors = [], requests = [];
const result = { status: "running", checks, errors };
const signal = (phase) => writeFile(resolve(output, phase), "observed\n");

async function login(page, origin, account) {
  await page.goto(origin);
  await page.getByLabel("아이디", { exact: true }).fill(account + ".login");
  await page.getByLabel("비밀번호", { exact: true }).fill(password);
  await page.getByRole("button", { name: "로그인", exact: true }).click();
  await page.waitForURL("**/supervisor");
}

async function readStudentFixture() {
  process.stdin.setEncoding("utf8");
  let input = "";
  for await (const chunk of process.stdin) input += chunk;
  return JSON.parse(input);
}

async function verifyAdministratorTimeline(origin) {
  const { cookies, ...studentFixture } = await readStudentFixture();
  const student = await browser.newPage();
  const admin = await browser.newPage();
  const requests = [];
  admin.on("request", request => {
    if (request.url().endsWith("/api/local-photos/requests") && request.method() === "POST")
      requests.push(request.postDataJSON());
  });
  try {
    await student.context().addCookies(cookies.map(cookie => ({ ...cookie, domain: "127.0.0.1" })))
      .catch(() => { throw new Error("Unable to set isolated student fixture cookies"); });
    cookies.length = 0;
    // Only this empty host page is intercepted. The browser imports and calls real application modules and API routes.
    await student.route(origin + "/timeline-photo-fixture", route => route.fulfill({
      contentType: "text/html", body: "<!doctype html><title>Isolated synthetic student fixture</title>",
    }));
    await student.goto(origin + "/timeline-photo-fixture");
    await login(admin, origin, "admin");
    await admin.goto(origin + "/supervisor/daily-report");
    const report = admin.getByRole("region", { name: "교사 일일 보고", exact: true });
    await report.getByLabel("운영일", { exact: true }).fill(day);
    await report.getByRole("button", { name: "보고 조회", exact: true }).click();
    const row = report.getByRole("region", { name: "학생별 발행 상태", exact: true })
      .getByRole("listitem").filter({ has: admin.getByText("Student", { exact: true }) });
    await row.getByRole("button", { name: "발행본 3 보기", exact: true }).click();
    const timeline = report.getByRole("region", { name: "하루 학습 타임라인", exact: true });
    const selectedSegment = timeline.getByRole("button", { name: /학습 단서 확인/ }).first();
    await selectedSegment.focus();
    await selectedSegment.press("Enter");
    await timeline.getByText(/선택 시각/).waitFor();
    assert.equal(await timeline.locator("img").count(), 0);
    const photo = timeline.getByRole("group").getByRole("button", { name: /휴대전화 사용 관찰/ });
    await photo.hover();
    assert.deepEqual(requests, [], "opening, non-event selection and hover must not request a photo");
    const studentTransfer = student.evaluate(async ({ deviceId, sessionId, capturedAt }) => {
      const { openLocalPhotoIndex } = await import("/lib/capture/indexed-db.ts");
      const { createLocalPhotoStore } = await import("/lib/capture/photo-store.ts");
      const { createBrowserCaptureLocks } = await import("/lib/capture/browser-locks.ts");
      const { pollPhoto, sendPhoto } = await import("/src/photo-relay/transport.ts");
      const owner = { facilityId: "facility", studentId: "student", deviceId };
      const canvas = document.createElement("canvas");
      canvas.width = 8;
      canvas.height = 8;
      const jpeg = await new Promise(resolve => canvas.toBlob(resolve, "image/jpeg"));
      const bytes = new Uint8Array(await jpeg.arrayBuffer());
      const contentHash = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)),
        byte => byte.toString(16).padStart(2, "0")).join("");
      const directory = await navigator.storage.getDirectory();
      const folderId = "end-report-timeline-photos";
      const handle = await directory.getDirectoryHandle(folderId, { create: true });
      const index = await openLocalPhotoIndex({ name: "end-report-timeline-fixture" });
      const signal = AbortSignal.timeout(15_000);
      try {
        await index.rememberFolder({ folderId, owner, handle });
        const store = createLocalPhotoStore({ index, locks: createBrowserCaptureLocks(),
          clock: { now: () => Date.parse(capturedAt) + 1_000 }, currentOwner: () => owner,
          authorizeRequest: async () => false, freeBytes: async () => null });
        const evidenceId = "timeline-browser-photo";
        const stored = await store.save({ capture: { schemaVersion: 1, ...owner, sessionId,
          captureId: "timeline-browser-capture", captureSequence: 1, capturedAt,
          captureStreamId: "fixture-stream", capturePurpose: "study_analysis", samplingPolicyVersion: "fixture-capture",
          analysisScheduleVersion: "fixture-analysis", analysisSlotId: "slot-0", analysisEligibility: "eligible",
          clockSyncId: null, clockUncertaintyMs: null, targetScope: "assigned_study_place",
          imageRef: { evidenceId, contentHash } }, evidenceId, captureTimeTrust: "unverified", bytes,
        mimeType: "image/jpeg", folderId, policy: { version: "fixture-retention", retentionDays: 7,
          maxLocalImageBytes: 100_000, minFreeBytes: 0, maxTransferGraceMs: 5000 } });
        if (stored.status !== "stored") throw new Error("Unable to save synthetic timeline photo: " + stored.reason);
        for (let attempt = 0; attempt < 80; attempt++) {
          const offer = await pollPhoto(owner, signal);
          if (offer) {
            if (offer.window?.sessionId !== sessionId) throw new Error("Wrong session in timeline window");
            const result = await store.readRelay(offer, (photoBytes, metadata) => sendPhoto(offer, photoBytes, signal, metadata), signal);
            if (result.status !== "consumed") throw new Error("Unable to relay timeline photo: " + result.reason);
            return { contentHash, capturedAt, byteSize: bytes.byteLength };
          }
          await new Promise(resolve => setTimeout(resolve, 100));
        }
        throw new Error("Timeline request was not assigned to its student fixture");
      } finally { index.close(); }
    }, studentFixture);
    const [, expected] = await Promise.all([photo.click(), studentTransfer]);
    const image = timeline.getByRole("img", { name: "학생 촬영 단말의 선택한 근거 사진" });
    await image.waitFor();
    const actual = await image.evaluate(async element => {
      await element.decode();
      const bytes = await fetch(element.src).then(response => response.arrayBuffer());
      const contentHash = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)),
        byte => byte.toString(16).padStart(2, "0")).join("");
      return { contentHash, byteSize: bytes.byteLength };
    });
    assert.equal(requests.length, 1);
    assert.equal(requests[0].kind, "observation");
    assert.equal(requests[0].revision, 3);
    assert.deepEqual(actual, { contentHash: expected.contentHash, byteSize: expected.byteSize });
    assert.equal(await timeline.locator(`time[datetime="${expected.capturedAt}"]`).count(), 1);
    await timeline.getByRole("button", { name: "사진 닫기", exact: true }).click();
    await image.waitFor({ state: "detached" });
    await timeline.getByText(/행동 관찰 구간/).click();
    const [ticket] = await Promise.all([
      admin.waitForResponse(response => response.url().endsWith("/api/local-photos/requests")
        && response.request().method() === "POST"),
      timeline.locator(".study-day-observations").getByRole("button", { name: /휴대전화 사용 관찰/ }).click(),
    ]);
    assert.equal(ticket.status(), 201);
    assert.equal(requests[1].segment, requests[0].segment);
    await timeline.getByRole("button", { name: "요청 취소" }).click();
    assert.equal(requests.length, 2);
    checks.push("Administrator's selected timeline range relays the exact JPEG from the original student's Chrome folder through Spring");
  } finally {
    await admin.context().close();
    await student.context().close();
  }
}

try {
  await server.listen(0);
  const origin = `http://127.0.0.1:${server.httpServer.address().port}`;
  browser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true });
  page = await browser.newPage({ viewport: { width: 1400, height: 1050 } });
  page.setDefaultTimeout(30_000);
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("request", (request) => requests.push(new URL(request.url()).pathname));
  await login(page, origin, "teacher");
  await page.goto(origin + "/supervisor/daily-report");
  const report = page.getByRole("region", { name: "교사 일일 보고", exact: true });
  const supervisorReport = page.getByRole("region", { name: "일일 보고", exact: true });
  assert.doesNotMatch(await supervisorReport.innerText(), /22시에 발행|02시에 보완/);
  await report.getByLabel("운영일", { exact: true }).fill(day);
  await report.getByRole("button", { name: "보고 조회", exact: true }).click();
  const list = report.getByRole("region", { name: "학생별 발행 상태", exact: true });
  const student = list.getByRole("listitem").filter({ hasText: "Student" });
  await student.getByText(/마지막 자료 처리 중/).waitFor();
  assert.equal(await list.getByText("Other", { exact: true }).count(), 0);
  assert.equal(await student.getByRole("button").count(), 0);
  await page.screenshot({ path: resolve(output, "processing.png"), fullPage: true });
  checks.push("Native teacher page shows actual pending END without another student's active session");
  await signal("pending-visible");

  const detail = report.getByRole("region", { name: "학생 보고", exact: true });
  await student.getByRole("button", { name: "발행본 1 보기", exact: true }).click();
  await detail.getByRole("heading", { name: "Student · 학생 발행본 1", exact: true }).waitFor();
  await detail.getByText("자료 상태: 관찰 자료 없음", { exact: true }).waitFor();
  await detail.getByText(/내 확인 완료/).waitFor();
  checks.push("Expired final wait is rendered as limited and revision-specific confirmation is visible");
  await signal("limited-visible");

  await student.getByRole("button", { name: "발행본 3 보기", exact: true }).click();
  await detail.getByRole("heading", { name: "Student · 학생 발행본 3", exact: true }).waitFor();
  assert.match(await detail.innerText(), /읽기·필기\s+2\/2회/);
  await detail.getByLabel("발행 이력", { exact: true }).selectOption("1");
  await detail.getByText(/내 확인 완료/).waitFor();
  await detail.getByLabel("발행 이력", { exact: true }).selectOption("3");
  await detail.getByText("미확인", { exact: true }).waitFor();
  const [confirmation] = await Promise.all([
    page.waitForResponse((response) => response.url().endsWith("/revisions/3/confirmation") &&
      response.request().method() === "POST"),
    detail.getByRole("button", { name: "이 발행본 확인", exact: true }).click(),
  ]);
  assert.equal(confirmation.status(), 200);
  assert.equal((await confirmation.json()).confirmation.target.revision, 3);
  await detail.getByText(/내 확인 완료/).waitFor();
  const timeline = detail.getByRole("region", {name: "하루 학습 타임라인", exact: true});
  const normal = timeline.getByRole("button", {name: /학습 단서 확인/});
  assert.equal(await normal.count(), 1);
  await normal.last().focus();
  await normal.last().press("Enter");
  await timeline.getByText(/선택 시각/).waitFor();
  await timeline.getByRole("group").getByRole("button", {name: /휴대전화 사용 관찰/}).press("Enter");
  assert.equal(await timeline.getByRole("button", {name: /사진 열기|사진 요청/}).count(), 0);
  await detail.getByText("선정 근거 사진", {exact: true}).click();
  await detail.getByText("end-fixture-local-photo", { exact: true }).waitFor();
  assert.equal(await detail.getByRole("img").count(), 0);
  await page.screenshot({ path: resolve(output, "latest.png"), fullPage: true });
  checks.push("Late correction and second END produce cumulative report; prior and latest teacher confirmations are distinct");

  await page.getByRole("button", { name: "기존 학습관 발행본", exact: true }).click();
  await report.getByLabel("운영일", { exact: true }).fill(legacyDay);
  await report.getByRole("button", { name: "보고 조회", exact: true }).click();
  const archive = report.getByRole("region", { name: "기존 발행 보고", exact: true });
  await archive.getByRole("button", { name: "Student · 발행본 1", exact: true }).click();
  await archive.getByRole("heading", { name: "Student · 발행본 1", exact: true }).waitFor();
  checks.push("Existing raw-full-v1 publication remains available from the archived view");
  assert.deepEqual(requests.filter(path => path.startsWith("/api/") && /(?:photo|evidence)/.test(path)), []);
  assert.deepEqual(errors, []);
  await verifyAdministratorTimeline(origin);
  result.status = "pass";
} catch (error) {
  result.status = "fail";
  result.error = String(error?.stack ?? error).replaceAll(password, "[redacted]");
  if (page) {
    await page.screenshot({ path: resolve(output, "failed.png"), fullPage: true }).catch(() => {});
    await writeFile(resolve(output, "failed-dom.txt"), await page.locator("body").innerText()).catch(() => {});
  }
  process.exitCode = 1;
} finally {
  await writeFile(resolve(output, "result.json"), JSON.stringify(result, null, 2) + "\n");
  await browser?.close();
  await server.close();
}
