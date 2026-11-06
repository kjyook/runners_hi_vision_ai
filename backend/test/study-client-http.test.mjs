import test from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { createServer } from "node:http";
import { StudentStudyController } from "../../frontend/lib/study/controller.ts";
import { createStudySessionTransport } from "../../frontend/lib/study/transport.ts";
import { createStudySessionHttpHandler } from "../dist/study/http.js";
import { studyHarness, query } from "./support/study-harness.mjs";

async function clients(t) {
  const h = await studyHarness(t);
  const server = createServer(createStudySessionHttpHandler(h.service, { maxJsonBytes: 4096, maxConcurrentRequests: 8, requestTimeoutMs: 2000 }));
  server.listen(0, "127.0.0.1"); await once(server, "listening");
  t.after(async () => { server.closeAllConnections(); await new Promise((resolve) => server.close(resolve)); });
  const origin = `http://127.0.0.1:${server.address().port}`;
  let sequence = 0;
  const make = (tab, alter = async (response) => response) => {
    const transport = createStudySessionTransport({ getAccessToken: () => "student", timeoutMs: 2000,
      fetch: async (path, options) => alter(await fetch(origin + path, options), path, options) });
    const controller = new StudentStudyController({ transport, nextCommandId: () => `client-command-${++sequence}` });
    controller.bindIdentity({ ...query, clientInstanceId: tab }); t.after(() => controller.destroy());
    return controller;
  };
  return { ...h, make };
}
test("student controller and fetch adapter drive real HTTP/SQLite start pause resume end", async (t) => {
  const h = await clients(t), c = h.make("tab-a");
  await c.refresh(); assert.deepEqual(c.getSnapshot().allowedActions, ["start"]);
  await c.command("start"); assert.equal(c.getSnapshot().captureAllowedBySession, true);
  const binding = c.captureBinding(); assert.equal(binding.studentId, query.studentId);
  await c.command("pause"); assert.equal(c.captureBinding(), null);
  await c.command("resume"); assert.equal(c.captureBinding().sessionId, binding.sessionId);
  await c.command("end"); assert.equal(c.getSnapshot().snapshot.session.state, "ended");
  assert.equal(c.captureBinding(), null);
  assert.deepEqual((await h.repository.transaction((tx) => tx.listEvents(binding.sessionId))).map((e) => e.kind), ["start", "pause", "resume", "end"]);
});
test("lost HTTP acknowledgement + another tab ends: exact retry cannot restore active state", async (t) => {
  const h = await clients(t); let drop = true;
  const a = h.make("tab-a", async (response, path) => {
    if (drop && path.endsWith("commands")) { drop = false; await response.text(); throw new Error("lost response"); }
    return response;
  });
  await a.refresh(); await a.command("start");
  assert.equal(a.getSnapshot().phase, "uncertain"); assert.equal(a.captureBinding(), null);
  const id = a.getSnapshot().pendingCommand.commandId;
  const b = h.make("tab-b"); await b.refresh();
  assert.equal(b.getSnapshot().controlledElsewhere, true); assert.deepEqual(b.getSnapshot().allowedActions, ["end"]);
  await b.command("end"); await a.refresh();
  assert.equal(a.getSnapshot().pendingCommand.commandId, id); await a.retryPending();
  assert.equal(a.getSnapshot().phase, "ready"); assert.equal(a.getSnapshot().snapshot.session.state, "ended");
  assert.equal(a.getSnapshot().pendingCommand, null); assert.equal(a.captureBinding(), null);
});
test("parallel student clients produce one active session, and revoked account cannot retry or capture", async (t) => {
  const h = await clients(t), a = h.make("tab-a"), b = h.make("tab-b");
  await Promise.all([a.refresh(), b.refresh()]); await Promise.all([a.command("start"), b.command("start")]);
  assert.equal([a, b].filter((c) => c.captureBinding() !== null).length, 1);
  assert.equal(a.getSnapshot().snapshot.session.sessionId, b.getSnapshot().snapshot.session.sessionId);
  h.state.session.revokedAt = h.state.now;
  await Promise.all([a.refresh(), b.refresh()]);
  assert.equal(a.getSnapshot().phase, "unauthorized"); assert.equal(b.getSnapshot().phase, "unauthorized");
  assert.equal(a.captureBinding(), null); assert.equal(b.captureBinding(), null);
});
