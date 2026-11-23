import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate as flush } from "node:timers/promises";
import { LiveStatusReporter, LIVE_REPORT_FRESH_MS } from "./live-reporter.ts";

const binding = { facilityId: "fac-1", studentId: "stu-1", deviceId: "dev-1", clientInstanceId: "ci", sessionId: "ses-1", sessionRevision: 1 };
const scope = { facilityId: "fac-1", studentId: "stu-1", deviceId: "dev-1" };
const factors = { person_visible: "yes", phone_interaction: "no", head_down: "no", reading_or_writing: "yes", desk_resting: "no" };
const envelope = (id, over = {}) => ({ scope, submission: { schemaVersion: 1, observationId: id, captureId: `cap-${id}`, analysisRevision: 1,
  analyzedAt: "2026-11-23T01:00:00.000Z", inferenceStatus: "success", factors, failureReason: null, model: {}, focus: null, ...over } });
function study(state = "active", bound = true) {
  return { captureBinding: () => (bound ? binding : null), getSnapshot: () => ({ study: { snapshot: { session: { state } } } }) };
}

test("진행 중 세션에서 새 판독만 한 번 보낸다(사진 없이 사진 ID 만)", async () => {
  const sent = [];
  const r = new LiveStatusReporter(study(), async (b) => { sent.push(b); });
  r.start();
  r.observe(envelope("o1"));
  await flush();
  assert.equal(sent.length, 1);
  assert.deepEqual(sent[0], { schemaVersion: 1, facilityId: "fac-1", studentId: "stu-1", sessionId: "ses-1", deviceId: "dev-1", reportId: "o1",
    capturedAt: "2026-11-23T01:00:00.000Z", analysis: "ok", factors, evidenceRef: "cap-o1" });
  assert.equal(await r.tick(), false, "같은 판독은 다시 보내지 않는다");
  r.observe(envelope("o2", { inferenceStatus: "failed", factors: null }));
  assert.equal(await r.tick(), true);
  assert.equal(sent[1].analysis, "unavailable");
  assert.equal(sent[1].factors, null);
  r.stop();
});

test("휴식(일시정지)·기기 미연결·오래된 판독·다른 기기 판독은 보내지 않는다", async () => {
  let now = 0;
  const sent = [];
  const send = async (b) => { sent.push(b); };
  const paused = new LiveStatusReporter(study("paused"), send, () => now); paused.start(); paused.observe(envelope("a"));
  assert.equal(await paused.tick(), false); paused.stop();
  const unbound = new LiveStatusReporter(study("active", false), send, () => now); unbound.start(); unbound.observe(envelope("b"));
  assert.equal(await unbound.tick(), false); unbound.stop();
  const other = new LiveStatusReporter(study(), send, () => now); other.start();
  other.observe({ ...envelope("c"), scope: { ...scope, deviceId: "dev-2" } });
  assert.equal(await other.tick(), false); other.stop();
  const stale = new LiveStatusReporter(study(), async () => { throw new Error("x"); }, () => now); stale.start();
  stale.observe(envelope("d"));
  now = LIVE_REPORT_FRESH_MS + 1;
  assert.equal(await stale.tick(), false); stale.stop();
  assert.equal(sent.length, 0);
});

test("보내지 못하면 실패 상태로 두고 다음 주기에 다시 보낸다", async () => {
  let fail = true;
  const r = new LiveStatusReporter(study(), async () => { if (fail) throw new Error("network"); });
  r.start();
  r.observe(envelope("e"));
  await flush();
  assert.equal(r.getSnapshot().phase, "failed");
  fail = false;
  assert.equal(await r.tick(), true);
  assert.equal(r.getSnapshot().phase, "sent");
  r.stop();
});
