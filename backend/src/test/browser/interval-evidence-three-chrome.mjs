/* global URL, document, crypto */
// Opt-in read regression only: genuine App/Spring/MySQL, synthetic compact input and normal JPEGs.
import assert from "node:assert/strict";
import { access, mkdir, readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { setTimeout as delay } from "node:timers/promises";

const [frontend, springPort, output] = process.argv.slice(2);
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
assert.ok(password && process.env.RHV_PLAYWRIGHT_MODULE && process.env.RHV_CHROME_PATH);
const redact = value => String(value).replaceAll(password, "[password-redacted]");
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
const contract = await import(pathToFileURL(resolve(frontend, "../packages/contracts/dist/index.js")));
await mkdir(output, { recursive: true });
const fixture = JSON.parse(await readFile(resolve(output, "fixture.json"), "utf8"));
assert.equal(fixture.readCapacity, 2); assert.ok(contract.validateReportIntervalEvidenceTarget(fixture.target).ok);
assert.equal(fixture.refs.length, 3); assert.equal(new Set(fixture.refs.map(ref => ref.contentHash)).size, 3);
const origin = "http://127.0.0.1:39947";
const server = await createServer({ root: frontend, configFile: resolve(frontend, "vite.config.ts"), cacheDir: resolve(output, "vite-cache"),
  server: { host: "127.0.0.1", port: 39947, strictPort: true, hmr: false, proxy: { "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false } } } });
let browser, context, teacher, phase = "starting", maxObservedUnfinishedRequests = 0;
const errors = [], network = [], activeReads = new Set(), checks = [];
const report = { status: "running", checks, scope: fixture.scope, readCapacity: fixture.readCapacity,
  limits: ["Synthetic compact episodes and ImageIO JPEGs; no camera/A/native OS folder or full rehearsal claim", "Seven-day virtual clock and direct existing TTL-aware owned-blob deletion; not automatic GC scheduler evidence",
    "Unfinished request notifications are a browser diagnostic, not measured server admission or source.read concurrency"] };
const write = (file, body) => writeFile(resolve(output, file), JSON.stringify(body, null, 2) + "\n");
const exists = async file => access(resolve(output, file)).then(() => true, () => false);
async function control(file) {
  const deadline = Date.now() + 45000;
  while (!await exists(file)) { assert.ok(Date.now() < deadline, `control_timeout:${file}`); await delay(25); }
  return JSON.parse(await readFile(resolve(output, file), "utf8"));
}
async function openTeacher(offset) {
  context = await browser.newContext({ viewport: { width: 1440, height: 1100 } });
  await context.addInitScript(offset => {
    const nativeNow = Date.now.bind(Date); Date.now = () => nativeNow() + offset;
    const made = [], revoked = [], active = new Set(), create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL);
    URL.createObjectURL = blob => { const url = create(blob); made.push(url); active.add(url); return url; };
    URL.revokeObjectURL = url => { revoked.push(url); active.delete(url); return revoke(url); };
    globalThis.__threeReadURLs = { made, revoked, active };
  }, offset);
  teacher = await context.newPage(); teacher.setDefaultTimeout(20000);
  teacher.on("pageerror", error => errors.push(redact(error.message)));
  // Notification lifetime is diagnostic only; source-read concurrency is tested with deferred ports.
  teacher.on("request", request => {
    if (phase === "ui" && request.url().includes("/evidence/assets/")) { activeReads.add(request); maxObservedUnfinishedRequests = Math.max(maxObservedUnfinishedRequests, activeReads.size); }
  });
  teacher.on("requestfinished", request => activeReads.delete(request));
  teacher.on("requestfailed", request => { activeReads.delete(request); network.push({ phase, path: new URL(request.url()).pathname, failure: request.failure()?.errorText }); });
  teacher.on("response", response => { if (response.url().includes("/api/")) network.push({ phase, path: new URL(response.url()).pathname, status: response.status() }); });
  await teacher.goto(origin);
  await teacher.getByLabel("아이디", { exact: true }).fill("teacher.login");
  await teacher.getByLabel("비밀번호", { exact: true }).fill(password);
  const loggedIn = teacher.waitForResponse(r => r.url().endsWith("/api/auth/login") && r.request().method() === "POST");
  await teacher.getByRole("button", { name: "로그인", exact: true }).click(); assert.equal((await loggedIn).status(), 204);
  const daily = teacher.getByRole("region", { name: "교사 일일 보고", exact: true });
  await daily.getByLabel("운영일", { exact: true }).fill(fixture.day); await daily.getByRole("button", { name: "보고 조회", exact: true }).click();
  await daily.getByRole("button", { name: /^Student · 발행본 1 · 15분 구간 자료/ }).click();
  const detail = daily.getByRole("region", { name: "학생 보고", exact: true });
  await detail.getByRole("heading", { name: "Student · 학생 발행본 1", exact: true }).waitFor(); return detail;
}
const jsonGet = path => teacher.evaluate(async path => { const r = await fetch(path, { cache: "no-store" }); return { status: r.status, proof: r.headers.get("X-RHV-Directory-Version"), body: await r.json() }; }, path);
const binaryGet = path => teacher.evaluate(async path => { const r = await fetch(path, { cache: "no-store" }), bytes = await r.arrayBuffer(); return { status: r.status, mime: r.headers.get("Content-Type"), bytes: bytes.byteLength,
  hash: Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), value => value.toString(16).padStart(2, "0")).join("") }; }, path);
const confirmationPath = `/api/reports/${fixture.target.facilityId}/students/${fixture.target.studentId}/${fixture.target.reportId}/revisions/${fixture.target.revision}/confirmation`;
try {
  await server.listen(); browser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true }); report.browserVersion = browser.version();
  phase = "ui"; const detail = await openTeacher(fixture.clockOffsetMs);
  const photos = detail.getByRole("img", { name: "선정된 관찰 근거 사진", exact: true });
  await photos.nth(2).waitFor(); assert.equal(await photos.count(), 3);
  const uiHashes = [];
  for (let i = 0; i < 3; i++) { await photos.nth(i).evaluate(img => img.decode()); assert.deepEqual(await photos.nth(i).evaluate(img => [img.naturalWidth, img.naturalHeight]), [32, 24]);
    const url = await photos.nth(i).getAttribute("src"); assert.match(url, /^blob:/); uiHashes.push((await binaryGet(url)).hash); }
  assert.deepEqual(uiHashes.sort(), fixture.refs.map(ref => ref.contentHash).sort());
  assert.equal(network.filter(event => event.phase === "ui" && event.path.includes("/evidence/assets/") && event.status !== undefined).length, 3);
  assert.ok(network.filter(event => event.phase === "ui" && event.path.includes("/evidence/assets/") && event.status !== undefined).every(event => event.status === 200));
  phase = "direct-validation"; const listed = await jsonGet(contract.reportIntervalEvidenceListPath(fixture.target));
  assert.equal(listed.status, 200); assert.ok(contract.validateReportIntervalEvidenceList(listed.body).ok); assert.equal(listed.proof, listed.body.directoryVersion); assert.deepEqual(listed.body.target, fixture.target); assert.deepEqual(listed.body.refs, fixture.refs);
  for (const ref of fixture.refs) { const image = await binaryGet(contract.reportIntervalEvidenceAssetPath(fixture.target, ref)); assert.equal(image.status, 200); assert.equal(image.mime, "image/jpeg"); assert.equal(image.hash, ref.contentHash); assert.ok(image.bytes > 0); }
  const confirmed = teacher.waitForResponse(r => r.url().endsWith("/confirmation") && r.request().method() === "POST");
  await detail.getByRole("button", { name: "이 발행본 확인", exact: true }).click(); const confirmResponse = await confirmed; assert.equal(confirmResponse.status(), 200);
  const originalConfirmation = (await confirmResponse.json()).confirmation; await detail.getByText(/내 확인 완료/).waitFor();
  await teacher.screenshot({ path: resolve(output, "three-photos.png"), fullPage: true });
  checks.push("actual_App_three_serial_HTTP_images_decode_and_hash_match_exact_frozen_target_before_direct_verification");
  await write("three-checked.json", { target: fixture.target, refs: listed.body.refs, uiHashes, maxObservedUnfinishedRequests, originalConfirmation });
  await context.close(); context = null; const expiry = await control("expiry.json"); phase = "expired";
  const expiredDetail = await openTeacher(expiry.clockOffsetMs); await expiredDetail.getByText(/내 확인 완료/).waitFor();
  assert.equal(await expiredDetail.getByRole("img", { name: "선정된 관찰 근거 사진", exact: true }).count(), 0);
  await expiredDetail.getByText("사진 보관 기간이 지났습니다.", { exact: true }).nth(2).waitFor();
  for (const ref of fixture.refs) assert.equal((await binaryGet(contract.reportIntervalEvidenceAssetPath(fixture.target, ref))).status, 410);
  const after = await jsonGet(contract.reportIntervalEvidenceListPath(fixture.target)); assert.equal(after.status, 200); assert.deepEqual(after.body.refs, fixture.refs);
  assert.deepEqual((await jsonGet(confirmationPath)).body.confirmation, originalConfirmation); assert.deepEqual(errors, []);
  await teacher.screenshot({ path: resolve(output, "expired-photos.png"), fullPage: true });
  checks.push("fresh_real_teacher_login_after_original_server_seven_days_sees_GET410_same_refs_and_confirmation");
  Object.assign(report, { status: "pass", target: fixture.target, refs: fixture.refs, uiHashes, maxObservedUnfinishedRequests, originalConfirmation, errors, network });
} catch (error) {
  Object.assign(report, { status: "fail", phase, error: redact(error?.stack ?? error), maxObservedUnfinishedRequests, errors, network }); process.exitCode = 1;
  if (teacher) { await teacher.screenshot({ path: resolve(output, "failure.png"), fullPage: true }).catch(() => {});
    await writeFile(resolve(output, "failure.html"), redact(await teacher.content())).catch(() => {});
    await write("failure-image-state.json", await teacher.evaluate(() => ({ text: document.body.innerText, images: [...document.images].map(img => ({ src: img.src, complete: img.complete, width: img.naturalWidth, height: img.naturalHeight })), urls: globalThis.__threeReadURLs ? { made: globalThis.__threeReadURLs.made.length, revoked: globalThis.__threeReadURLs.revoked.length, active: globalThis.__threeReadURLs.active.size } : null }))).catch(() => {}); }
} finally {
  await write("result.json", report); await context?.close(); await browser?.close(); await server.close();
}
