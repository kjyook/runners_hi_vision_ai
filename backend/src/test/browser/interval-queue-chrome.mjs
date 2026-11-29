/* global AbortController */
import assert from "node:assert/strict";
import { readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL, URL } from "node:url";
import { setTimeout as delay } from "node:timers/promises";

const [frontend, springPort, output] = process.argv.slice(2);
const fixture = JSON.parse(await readFile(resolve(output, "input.json"), "utf8"));
const cookies = JSON.parse(process.env.RHV_INTERVAL_QUEUE_BROWSER_COOKIES ?? "null");
delete process.env.RHV_INTERVAL_QUEUE_BROWSER_COOKIES;
assert.ok(Array.isArray(cookies) && cookies.length);
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
const server = await createServer({
  root: frontend, configFile: resolve(frontend, "vite.config.ts"), cacheDir: resolve(output, "vite-cache"),
  plugins: [{ name: "interval-queue-test-page", configureServer(vite) {
    vite.middlewares.use("/__interval-queue", (_request, response) => {
      response.setHeader("Content-Type", "text/html");
      response.end("<!doctype html><title>Native interval outbox integration test</title>");
    });
  } }],
  server: { host: "127.0.0.1", port: 39949, strictPort: true, hmr: false, proxy: {
    "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false },
  } },
});
let browser;
try {
  await server.listen();
  browser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true });
  const context = await browser.newContext();
  const operations = [];
  context.on("request", request => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith("/api/study-intervals/")) operations.push({path, method: request.method()});
  });
  const origin = "http://127.0.0.1:39949";
  await context.addCookies(cookies.map(cookie => ({ ...cookie, url: origin })));
  let page = await context.newPage();
  await page.goto(origin + "/__interval-queue");
  const saved = await page.evaluate(async ({ submission, now }) => {
    const { openStudyDetailStore } = await import("/src/capture/study-detail-store.ts");
    const { StudyIntervalOutbox } = await import("/src/capture/study-interval-outbox.ts");
    const { createStudyIntervalTransport } = await import("/src/capture/study-interval-transport.ts");
    const policy = { maxRecords: 10, maxPayloadBytes: 2_000_000, maxAttempts: 3,
      retryDelayMs: 1_000, entryTtlMs: 86_400_000, ackRetentionMs: 3_600_000, leaseMs: 30_000 };
    const { facilityId, studentId, deviceId } = submission.batch.scope;
    const owner = { accountId: "student", facilityId, studentId, deviceId };
    const store = await openStudyDetailStore({ name: "native-interval-queue", clock: { now: () => now } });
    const outbox = new StudyIntervalOutbox(store, { now: () => now }, policy);
    await outbox.enqueue(owner, submission, now);
    const claimed = await outbox.claim(owner, "first-native-lease");
    const queued = await createStudyIntervalTransport().sync(claimed.entry.submission, new AbortController().signal);
    if (queued.status !== "queued") throw new Error("Expected RabbitMQ admission before MySQL commit");
    await outbox.awaitCommit(claimed, queued.receiptId);
    const state = (await outbox.list(owner))[0].entry;
    store.close();
    return { owner, policy, state, queued };
  }, fixture);
  assert.equal(saved.state.state, "queued");
  assert.equal(saved.state.attempts, 0);
  assert.equal(saved.state.batchReceipt, null);
  assert.equal(saved.queued.submissionHash, saved.state.bodyHash);
  assert.match(saved.state.receiptId, /^[a-f0-9]{64}$/);
  await writeFile(resolve(output, "queued"), "queued");
  // Discard the page and its JS objects. Next delivery is loaded directly from native IndexedDB.
  await page.close();
  page = await context.newPage();
  await page.goto(origin + "/__interval-queue");
  let settled = null;
  for (let attempt = 0; attempt < 50 && settled === null; attempt++) {
    settled = await page.evaluate(async ({ owner, policy, clockAt, hash }) => {
      const { openStudyDetailStore } = await import("/src/capture/study-detail-store.ts");
      const { StudyIntervalOutbox } = await import("/src/capture/study-interval-outbox.ts");
      const { createStudyIntervalTransport } = await import("/src/capture/study-interval-transport.ts");
      const clock = { now: () => clockAt };
      const store = await openStudyDetailStore({ name: "native-interval-queue", clock });
      try {
        const outbox = new StudyIntervalOutbox(store, clock, policy);
        const claimed = await outbox.claim(owner, "reloaded-native-lease");
        if (!claimed || claimed.entry.bodyHash !== hash) throw new Error("Frozen IndexedDB request did not survive reload");
        if (!claimed.entry.receiptId) throw new Error("The local receipt ID did not survive reload");
        const result = await createStudyIntervalTransport().receipt(claimed.entry.receiptId, new AbortController().signal);
        if (result.status === "pending") { await outbox.awaitCommit(claimed, claimed.entry.receiptId); return null; }
        if (result.status) throw new Error("Server requested an unexpected upload");
        if (!await outbox.settle(claimed, result)) throw new Error("Failed to persist committed HTTP outcome");
        return (await outbox.list(owner))[0].entry;
      } finally {
        store.close();
      }
    }, { owner: saved.owner, policy: saved.policy, clockAt: fixture.now + (attempt + 1) * 31_000, hash: saved.state.bodyHash });
    if (settled === null) await delay(200);
  }
  assert.ok(settled);
  assert.equal(settled.state, "acknowledged");
  assert.deepEqual(settled.submission, saved.state.submission);
  assert.ok(settled.batchReceipt);
  assert.equal(operations.filter(op => op.method === "POST" && op.path.endsWith("/sync")).length, 1);
  assert.ok(operations.some(op => op.method === "GET" && op.path.endsWith(saved.state.receiptId)));
  await writeFile(resolve(output, "committed.json"), JSON.stringify(settled.batchReceipt));
} catch (error) {
  const message = cookies.reduce((text, cookie) => text.replaceAll(cookie.value, "[session-redacted]"), String(error));
  process.stderr.write(message + "\n");
  process.exitCode = 1;
} finally {
  await browser?.close();
  await server.close();
}
