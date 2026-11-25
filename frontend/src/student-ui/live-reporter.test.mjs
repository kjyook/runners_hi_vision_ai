import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate as flush } from "node:timers/promises";
import { LiveStatusReporter, LIVE_REPORT_FRESH_MS } from "./live-reporter.ts";

const binding = { facilityId: "fac-1", studentId: "stu-1", deviceId: "dev-1", clientInstanceId: "ci", sessionId: "ses-1", sessionRevision: 1 };
const frame = { sessionId: "ses-1", capturedAt: "2026-11-23T00:59:55.000Z" };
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
  r.observe(envelope("o1"), frame);
  await flush();
  assert.equal(sent.length, 1);
  assert.deepEqual(sent[0], { schemaVersion: 1, facilityId: "fac-1", studentId: "stu-1", sessionId: "ses-1", deviceId: "dev-1", reportId: "o1",
    capturedAt: frame.capturedAt, analysis: "ok", factors, evidenceRef: "cap-o1" });
  assert.equal(await r.tick(), false, "같은 판독은 다시 보내지 않는다");
  r.observe(envelope("o2", { inferenceStatus: "failed", factors: null }), frame);
  assert.equal(await r.tick(), true);
  assert.equal(sent[1].analysis, "unavailable");
  assert.equal(sent[1].factors, null);
  r.stop();
});

test("휴식(일시정지)·기기 미연결·오래된 판독·다른 기기 판독은 보내지 않는다", async () => {
  let now = 0;
  const sent = [];
  const send = async (b) => { sent.push(b); };
  const paused = new LiveStatusReporter(study("paused"), send, () => now); paused.start(); paused.observe(envelope("a"), frame);
  assert.equal(await paused.tick(), false); paused.stop();
  const unbound = new LiveStatusReporter(study("active", false), send, () => now); unbound.start(); unbound.observe(envelope("b"), frame);
  assert.equal(await unbound.tick(), false); unbound.stop();
  const other = new LiveStatusReporter(study(), send, () => now); other.start();
  other.observe({ ...envelope("c"), scope: { ...scope, deviceId: "dev-2" } }, frame);
  assert.equal(await other.tick(), false); other.stop();
  const stale = new LiveStatusReporter(study(), async () => { throw new Error("x"); }, () => now); stale.start();
  stale.observe(envelope("d"), frame);
  now = LIVE_REPORT_FRESH_MS + 1;
  assert.equal(await stale.tick(), false); stale.stop();
  assert.equal(sent.length, 0);
});

test("보내지 못하면 실패 상태로 두고 다음 주기에 다시 보낸다", async () => {
  let fail = true;
  const r = new LiveStatusReporter(study(), async () => { if (fail) throw new Error("network"); });
  r.start();
  r.observe(envelope("e"), frame);
  await flush();
  assert.equal(r.getSnapshot().phase, "failed");
  fail = false;
  assert.equal(await r.tick(), true);
  assert.equal(r.getSnapshot().phase, "sent");
  r.stop();
});

test("같은 기기에 새 세션이 시작되면 늦은 판독과 이전 전송의 응답을 버린다", async t => {
  const sent = [];
  let active = binding;
  let resolveOld;
  const pending = new Promise(resolve => { resolveOld = resolve; });
  const r = new LiveStatusReporter({ ...study(), captureBinding: () => active }, async body => {
    sent.push(body);
    if (body.reportId === "old") await pending;
  });
  t.after(() => { resolveOld(); r.stop(); });
  r.start();
  r.observe(envelope("old"), frame);
  active = { ...binding, sessionId: "ses-2" };
  assert.equal(await r.tick(), false);
  r.stop();
  r.start();
  r.observe(envelope("late-old"), frame);
  resolveOld();
  await flush();
  assert.equal(r.getSnapshot().phase, "waiting");
  assert.equal(await r.tick(), false);
  r.observe(envelope("new"), { ...frame, sessionId: "ses-2" });
  await flush();
  assert.deepEqual(sent.map(({ sessionId, reportId }) => [sessionId, reportId]), [["ses-1", "old"], ["ses-2", "new"]]);
  assert.equal(r.getSnapshot().phase, "sent");
});
