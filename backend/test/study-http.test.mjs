import test from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import { createStudySessionHttpHandler } from "../dist/study/http.js";
import { studyHarness, command, query } from "./support/study-harness.mjs";
async function http(t) {
  const h = await studyHarness(t);
  const server = createServer(createStudySessionHttpHandler(h.service, { maxJsonBytes: 2048, maxConcurrentRequests: 4, requestTimeoutMs: 2000 }));
  server.listen(0, "127.0.0.1"); await once(server, "listening");
  t.after(async () => { server.closeAllConnections(); await new Promise((resolve) => server.close(resolve)); });
  const origin = `http://127.0.0.1:${server.address().port}`;
  const post = (path, body, credential = "student") => fetch(origin + path, { method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${credential}` }, body: JSON.stringify(body) });
  return { ...h, origin, post };
}
test("real HTTP + SQLite command replay, conflict and session read", async (t) => {
  const h = await http(t);
  const response = await h.post("/study/session/commands", command());
  assert.equal(response.status, 200); assert.equal(response.headers.get("cache-control"), "private, no-store");
  const result = await response.json(); assert.equal(result.status, "applied");
  const retry = await h.post("/study/session/commands", command()); assert.equal((await retry.json()).status, "duplicate");
  const conflict = await h.post("/study/session/commands", command({ commandId: "different" })); assert.equal(conflict.status, 409);
  const current = await h.post("/study/session/read", query); assert.equal((await current.json()).snapshot.session.sessionId, result.sessionId);
});
test("HTTP rejects unauthenticated/cross-student/overlarge/extra fields and exposes no credentials or DB path", async (t) => {
  const h = await http(t);
  assert.equal((await fetch(h.origin + "/study/session/read", { method: "POST" })).status, 401);
  const denied = await h.post("/study/session/read", query, "foreign"); assert.equal(denied.status, 403);
  assert.equal((await denied.text()).includes(h.directory), false);
  assert.equal((await h.post("/study/session/commands", { ...command(), role: "student" })).status, 400);
  assert.equal((await h.post("/study/session/commands", { padding: "x".repeat(3000) })).status, 413);
  assert.equal((await fetch(h.origin + "/study/session/read")).status, 405);
  assert.equal((await h.post("/study/session/read?studentId=other", query)).status, 404);
});
test("late acknowledgement recovery is visible through a fresh HTTP client", async (t) => {
  const h = await http(t);
  await h.post("/study/session/commands", command());
  const state = (await (await h.post("/study/session/read", query)).json()).snapshot;
  await h.post("/study/session/commands", command({ kind: "end", commandId: "end", expectedRevision: state.revision, sessionId: state.session.sessionId }));
  const retry = await (await h.post("/study/session/commands", command())).json();
  assert.equal(retry.status, "duplicate"); assert.equal(retry.snapshot.session.state, "ended");
});
