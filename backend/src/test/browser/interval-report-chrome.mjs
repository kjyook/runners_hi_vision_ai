import assert from "node:assert/strict";
import { mkdir, writeFile, access } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL, URL } from "node:url";
import { setTimeout as delay } from "node:timers/promises";

// Opt-in real App/Vite/Chrome test. The JUnit fixture owns the live Spring/MySQL server,
// original compact/raw intake, publication and journaled assignment revocation.
const [frontend, springPort, day, output, legacyDay, legacyTargetJson] = process.argv.slice(2);
const legacyTarget = JSON.parse(legacyTargetJson);
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
assert.ok(password && process.env.RHV_PLAYWRIGHT_MODULE && process.env.RHV_CHROME_PATH);
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
await mkdir(output, { recursive: true });
const server = await createServer({
  root: frontend, configFile: resolve(frontend, "vite.config.ts"), cacheDir: resolve(output, "vite-cache"),
  server: { host: "127.0.0.1", port: 39944, strictPort: true, hmr: false,
    proxy: { "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false } } },
});
let browser, page;
const errors = [], checks = [], photoTransferRequests = [];
const report = { status: "running", browser: "native Google Chrome", app: "frontend/src/App.tsx", checks };
const exists = async (path) => { try { await access(path); return true; } catch { return false; } };
const waitFile = async (file) => {
  const until = Date.now() + 20000;
  while (!await exists(resolve(output, file))) {
    assert.ok(Date.now() < until, "journaled fixture control timed out");
    await delay(50);
  }
};
try {
  await server.listen();
  browser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true });
  page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
  page.setDefaultTimeout(20000);
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("request", (request) => {
    const path = new globalThis.URL(request.url()).pathname;
    if (path.startsWith("/api/") && /(?:^|\/)(?:evidence|interval-evidence)(?:\/|$)/.test(path)) photoTransferRequests.push(path);
  });
  await page.goto("http://127.0.0.1:39944/");
  await page.getByLabel("아이디", { exact: true }).fill("teacher.login");
  await page.getByLabel("비밀번호", { exact: true }).fill(password);
  await page.getByRole("button", { name: "로그인", exact: true }).click();
  await page.getByRole("heading", { name: "일일 학습 보고", exact: true }).waitFor();
  const daily = page.getByRole("region", { name: "교사 일일 보고", exact: true });
  await daily.getByLabel("운영일", { exact: true }).fill(day);
  await daily.getByRole("button", { name: "보고 조회", exact: true }).click();
  const detail = daily.getByRole("region", { name: "학생 보고", exact: true });
  const select = async (name, revision, source) => {
    await daily.getByRole("button", { name: new RegExp(`^${name} · 발행본 ${revision} · ${source}`) }).click();
    await detail.getByRole("heading", { name: `${name} · 학생 발행본 ${revision}`, exact: true }).waitFor();
  };
  const confirm = async (revision) => {
    await detail.getByText("이 학생 발행본은 미확인입니다.", { exact: true }).waitFor();
    const [response] = await Promise.all([
      page.waitForResponse((r) => r.url().endsWith("/confirmation") && r.request().method() === "POST"),
      detail.getByRole("button", { name: "이 발행본 확인", exact: true }).click(),
    ]);
    assert.equal(response.status(), 200);
    await detail.getByText(/내 확인 완료/).waitFor();
    const receipt = (await response.json()).confirmation;
    assert.equal(receipt.target.revision, revision);
    return receipt;
  };
  await select("구간 이름", 2, "15분 구간 자료");
  await detail.getByText(/interval-v1 · 15분 기본 구간/).waitFor();
  assert.match(await detail.innerText(), /읽기·필기\s+1\/1회/);
  assert.equal(await detail.getByText(/집중 추정 참고 지수/).count(), 0);
  checks.push("real app login, actual bounded index/detail and interval ratios without numeric focus");
  const initialDirectory = await page.evaluate(async (date) => (await fetch(`/api/reports/facility/${date}/index`)).headers.get("X-RHV-Directory-Version"), day);
  assert.match(initialDirectory, /^directory-v[1-9][0-9]*$/);
  const second = await confirm(2);
  await detail.getByRole("button", { name: "이전 학생 발행본 보기", exact: true }).click();
  await detail.getByRole("heading", { name: "구간 이름 · 학생 발행본 1", exact: true }).waitFor();
  const references = detail.getByRole("region", { name: "선정 근거 사진", exact: true });
  await references.getByText("chrome-local-photo-reference", { exact: true }).waitFor();
  assert.equal(await references.getByRole("img").count(), 0);
  assert.equal(await references.getByRole("link").count(), 0);
  assert.deepEqual(photoTransferRequests, []);
  checks.push("the exact published report shows the stored local reference with no image or photo API request");
  const first = await confirm(1);
  assert.notEqual(first.confirmationId, second.confirmationId);
  await daily.getByRole("button", { name: "이전 학습관 발행본 보기", exact: true }).click();
  await select("구간 이름", 1, "15분 구간 자료");
  await detail.getByText(/내 확인 완료/).waitFor();
  checks.push("previous student/facility revisions retain exact separate first confirmation receipts");
  await select("Other", 1, "원관찰 자료");
  await detail.getByText(/원관찰 타임라인/).waitFor();
  assert.match(await detail.innerText(), /사진 관찰/);
  checks.push("raw-observations-v1 source renders its actual raw timeline alongside interval reports");
  await select("무관찰 이름", 1, "관찰 자료 없음");
  await detail.getByText(/자료 없는 구간을 정상 학습이나 자리비움으로 판정하지 않습니다/).waitFor();
  checks.push("historical named roster retains no-observation student");
  // The shared date form must dispatch the genuine old storage format through its legacy hint.
  await daily.getByLabel("운영일", { exact: true }).fill(legacyDay);
  const legacyRoot = `/api/reports/facility/${legacyDay}`;
  const [legacyIndex, legacyDayResponse] = await Promise.all([
    page.waitForResponse((r) => new URL(r.url()).pathname === `${legacyRoot}/index`),
    page.waitForResponse((r) => new URL(r.url()).pathname === legacyRoot),
    daily.getByRole("button", { name: "보고 조회", exact: true }).click(),
  ]);
  assert.equal(legacyIndex.status(), 200);
  assert.equal(legacyDayResponse.status(), 200);
  const legacyStatus = await page.evaluate(async (root) => {
    const statuses = [];
    for (const path of [root + "/index", root]) {
      const response = await fetch(path, { cache: "no-store" });
      statuses.push([response.status, (await response.json()).status]);
    }
    return statuses;
  }, legacyRoot);
  assert.deepEqual(legacyStatus, [[200, "legacy"], [200, "available"]]);
  const legacy = daily.getByRole("region", { name: "기존 발행 보고", exact: true });
  const legacyDetail = legacy.getByRole("region", { name: "학생 보고", exact: true });
  const legacyPath = `${legacyRoot}/students/${legacyTarget.studentId}/${legacyTarget.reportId}/revisions/${legacyTarget.revision}`;
  const [legacyExact] = await Promise.all([
    page.waitForResponse((r) => new URL(r.url()).pathname === legacyPath),
    legacy.getByRole("button", { name: "구간 이름 · 발행본 1", exact: true }).click(),
  ]);
  assert.equal(legacyExact.status(), 200);
  const legacyDocument = await page.evaluate(async (path) => {
    const response = await fetch(path, { cache: "no-store" });
    return response.status === 200 ? (await response.json()).report.reports[0] : null;
  }, legacyPath);
  assert.ok(legacyDocument);
  assert.equal(legacyDocument.reportId, legacyTarget.reportId);
  assert.equal(legacyDocument.revision, legacyTarget.revision);
  assert.notEqual(legacyDocument.reportId, first.target.reportId);
  await legacyDetail.getByRole("heading", { name: "구간 이름 · 발행본 1", exact: true }).waitFor();
  await legacyDetail.getByText("이 발행본은 미확인입니다.", { exact: true }).waitFor();
  const [legacyConfirmed] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith("/confirmation") && r.request().method() === "POST"),
    legacyDetail.getByRole("button", { name: "이 발행본 확인", exact: true }).click(),
  ]);
  assert.equal(legacyConfirmed.status(), 200);
  const legacyReceipt = (await legacyConfirmed.json()).confirmation;
  assert.deepEqual(legacyReceipt.target, { facilityId: legacyTarget.facilityId, studentId: legacyTarget.studentId,
    reportId: legacyTarget.reportId, revision: legacyTarget.revision });
  assert.notEqual(legacyReceipt.confirmationId, first.confirmationId);
  assert.notEqual(legacyReceipt.confirmationId, second.confirmationId);
  await legacyDetail.getByText(/^확인 완료/).waitFor();
  await page.screenshot({ path: resolve(output, "legacy-published.png"), fullPage: true });
  await daily.getByRole("button", { name: "보고 조회", exact: true }).click();
  await legacy.getByRole("button", { name: "구간 이름 · 발행본 1", exact: true }).click();
  await legacyDetail.getByText(/^확인 완료/).waitFor();
  const originalLegacyReceipt = await page.evaluate(async (target) => (await (await fetch(
    `/api/reports/${target.facilityId}/students/${target.studentId}/${target.reportId}/revisions/${target.revision}/confirmation`)).json()).confirmation, legacyTarget);
  assert.deepEqual(originalLegacyReceipt, legacyReceipt);
  report.legacy = { serviceDate: legacyDay, storageKind: "raw-full-v1", indexHint: "legacy",
    dayHttp: legacyDayResponse.status(), exactDetailHttp: legacyExact.status(), confirmation: legacyReceipt,
    originalReceiptRetained: true, source: "explicit empty raw AggregationInput passed through actual legacy engine and MySQL repository; compatibility fixture only" };
  checks.push("shared App form auto-dispatches real raw-full-v1 index legacy hint to original legacy UI/detail and exact original confirmation; bounded and legacy identities coexist");
  await daily.getByLabel("운영일", { exact: true }).fill(day);
  await daily.getByRole("button", { name: "보고 조회", exact: true }).click();
  await select("구간 이름", 2, "15분 구간 자료");
  await detail.getByText(/내 확인 완료/).waitFor();
  await page.screenshot({ path: resolve(output, "published.png"), fullPage: true });
  await writeFile(resolve(output, "revoke-request"), "student\n");
  await waitFile("revoke-complete");
  await page.evaluate(() => globalThis.window.dispatchEvent(new globalThis.Event("focus")));
  await page.waitForFunction(() => !globalThis.document.querySelector('[aria-label="교사 일일 보고"]')?.textContent.includes("구간 이름"));
  assert.equal(await detail.getByRole("heading", { name: /구간 이름/ }).count(), 0);
  assert.equal(await daily.getByRole("button", { name: /^구간 이름 · 발행본/ }).count(), 0);
  assert.equal(await detail.getByRole("button", { name: "이 발행본 확인", exact: true }).count(), 0);
  const denied = await page.evaluate(async (target) => {
    const root = `/api/reports/facility/students/${target.studentId}/${target.reportId}/revisions/${target.revision}/confirmation`;
    const csrf = await (await fetch("/api/auth/csrf")).json();
    return { get: (await fetch(root)).status, post: (await fetch(root, { method: "POST", headers: { "X-CSRF-TOKEN": csrf.token } })).status };
  }, second.target);
  assert.deepEqual(denied, { get: 403, post: 403 });
  const freshDirectory = await page.evaluate(async (date) => {
    const response = await fetch(`/api/reports/facility/${date}/index`);
    const body = await response.json();
    return { status: response.status, version: response.headers.get("X-RHV-Directory-Version"), students: body.items?.map((row) => row.studentId) };
  }, day);
  assert.equal(freshDirectory.status, 200);
  assert.match(freshDirectory.version, /^directory-v[1-9][0-9]*$/);
  assert.notEqual(freshDirectory.version, initialDirectory);
  assert.deepEqual(freshDirectory.students, ["other", "quiet"]);
  report.directoryProof = { before: initialDirectory, after: freshDirectory.version, visibleStudents: freshDirectory.students };
  checks.push("journaled assignment revocation revalidates actual directory version and clears DOM; exact confirmation GET/POST denied403");
  await page.screenshot({ path: resolve(output, "revoked.png"), fullPage: true });
  assert.deepEqual(errors, []);
  assert.deepEqual(photoTransferRequests, []);
  Object.assign(report, { status: "pass", confirmations: { first, second }, denied, errors,
    limits: ["Legacy raw-full-v1 storage/UI/confirmation uses an explicit empty synthetic raw aggregation fixture, not historical raw ingestion or a photo/model end-to-end claim", "Synthetic labels and accounts; no student/model accuracy claim"] });
} catch (error) {
  Object.assign(report, { status: "fail", error: String(error?.stack ?? error).replaceAll(password, "[redacted]"), errors });
  if (page) {
    await page.screenshot({ path: resolve(output, "failed.png"), fullPage: true }).catch(() => {});
    await writeFile(resolve(output, "failed-dom.txt"), (await page.locator("body").innerText()).replaceAll(password, "[redacted]")).catch(() => {});
  }
  process.exitCode = 1;
} finally {
  await writeFile(resolve(output, "result.json"), JSON.stringify(report, null, 2) + "\n");
  await browser?.close();
  await server.close();
}
