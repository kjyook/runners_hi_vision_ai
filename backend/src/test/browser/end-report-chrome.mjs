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

try {
  await server.listen(0);
  const origin = `http://127.0.0.1:${server.httpServer.address().port}`;
  browser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true });
  page = await browser.newPage({ viewport: { width: 1400, height: 1050 } });
  page.setDefaultTimeout(30_000);
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("request", (request) => requests.push(new URL(request.url()).pathname));
  await page.goto(origin);
  await page.getByLabel("아이디", { exact: true }).fill("teacher.login");
  await page.getByLabel("비밀번호", { exact: true }).fill(password);
  await page.getByRole("button", { name: "로그인", exact: true }).click();
  await page.waitForURL("**/supervisor");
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
