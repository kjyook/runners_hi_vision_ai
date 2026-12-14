import { URLSearchParams } from "node:url";
import { Buffer } from "node:buffer";
import assert from "node:assert/strict";
import test from "node:test";
import { createServer } from "node:http";
import { once } from "node:events";
import { createEvidenceHttpHandler } from "../dist/evidence/http.js";
import { evidenceHarness, scope, binding, usage, command, picture } from "./support/evidence-harness.mjs";

async function httpHarness(t) {
  const h = await evidenceHarness(t);
  const server = createServer(createEvidenceHttpHandler(h.service, { maxJsonBytes: 8192, maxConcurrentUploads: 2, requestTimeoutMs: 2000 }));
  server.listen(0, "127.0.0.1"); await once(server, "listening");
  t.after(async () => { server.closeAllConnections(); await new Promise((resolve) => server.close(resolve)); });
  const origin = `http://127.0.0.1:${server.address().port}`;
  const post = (path, payload, credential = "student") => fetch(origin + path, { method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${credential}` }, body: JSON.stringify(payload) });
  return { ...h, origin, post };
}

test("actual HTTP with private disk + SQLite: local reference -> teacher selection -> device poll/upload -> authorized image", async (t) => {
  const h = await httpHarness(t);
  assert.equal((await h.post("/evidence/local", h.local)).status, 200);
  assert.equal(h.state.puts, 0);
  const requestResponse = await h.post("/evidence/requests", command({ usage: { ...usage, purpose: "teacher_evidence" } }), "teacher");
  assert.equal(requestResponse.status, 200); const request = (await requestResponse.json()).value;
  const pending = await h.post("/evidence/poll", scope); assert.equal((await pending.json()).value[0].requestId, request.requestId);
  const upload = await fetch(`${h.origin}/evidence/uploads/${request.requestId}?${new URLSearchParams(scope)}`, {
    method: "PUT", headers: { authorization: "Bearer student", "content-type": "image/png" }, body: picture });
  assert.equal(upload.status, 200); const ack = await upload.json(); assert.equal(ack.status, "stored");
  const image = await h.post(`/evidence/assets/${ack.assetId}`, { binding, usage: { ...usage, purpose: "teacher_evidence" } }, "teacher");
  assert.equal(image.status, 200); assert.equal(image.headers.get("cache-control"), "private, no-store");
  assert.deepEqual(Buffer.from(await image.arrayBuffer()), picture);
  assert.equal(JSON.stringify(ack).includes("storageKey"), false);
});

test("HTTP cannot mint job scope, accept URL paths or expose an image to another teacher", async (t) => {
  const h = await httpHarness(t); await h.register(); const ack = await h.upload((await h.request()).requestId);
  assert.equal((await fetch(h.origin + "/evidence/poll", { method: "POST" })).status, 401);
  assert.equal((await h.post("/evidence/jobs", command(), "teacher")).status, 404);
  assert.equal((await h.post("/evidence/requests", command(), "teacher")).status, 400);
  assert.equal((await h.post("/evidence/local", { ...h.local, path: "/private/photo" })).status, 400);
  const denied = await h.post(`/evidence/assets/${ack.assetId}`, { binding, usage }, "foreign");
  assert.equal(denied.status, 403); assert.equal((await denied.text()).includes(h.directory), false);
});

test("HTTP rejects missing/duplicate upload scopes before consuming a photo", async (t) => {
  const h = await httpHarness(t); await h.register(); const request = await h.request();
  const response = await fetch(`${h.origin}/evidence/uploads/${request.requestId}?${new URLSearchParams(scope)}&studentId=student-b`, {
    method: "PUT", headers: { authorization: "Bearer student", "content-type": "image/png" }, body: picture });
  assert.equal(response.status, 400); assert.equal(h.state.puts, 0);
});
