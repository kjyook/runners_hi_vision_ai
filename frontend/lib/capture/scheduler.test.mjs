import test, { mock } from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { createHash } from "node:crypto";
import { StudyCaptureProducer, bindCaptureLifecycle } from "./scheduler.ts";
import { BrowserCameraError } from "./browser-camera.ts";

const { Blob, structuredClone, TextEncoder } = globalThis;
const base = Date.parse("2026-11-03T01:00:00.000Z");
const binding = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a",
  clientInstanceId: "tab-a", sessionId: "session-a", sessionRevision: 1 };
const run = { binding, captureStreamId: "stream-a", slotIdPrefix: "slot-a", folderId: "folder-a",
  policy: { version: "capture-v1", analysisScheduleVersion: "analysis-v1", cadenceMs: 20_000,
    maxLatenessMs: 500, frameTimeoutMs: 5_000, processingTimeoutMs: 10_000,
    mimeType: "image/jpeg", targetScope: "assigned_study_place" },
  storagePolicy: { version: "retention-v1", retentionDays: 7, maxLocalImageBytes: 1_000_000,
    minFreeBytes: 0, maxTransferGraceMs: 5_000 } };
function deferred() {
  let resolve, reject;
  const promise = new Promise((a, b) => { resolve = a; reject = b; });
  return { promise, resolve, reject };
}
const pendingDigests = new Set();
test.before(() => {
  const subtle = globalThis.crypto.subtle;
  const digest = subtle.digest.bind(subtle);
  mock.method(subtle, "digest", (...args) => {
    const pending = digest(...args).finally(() => pendingDigests.delete(pending));
    pendingDigests.add(pending);
    return pending;
  });
});
test.after(() => mock.restoreAll());

async function flush() {
  for (let i = 0; i < 5; i++) {
    await setImmediate();
    // Complete the real Web Crypto work before advancing the fixture clock.
    await Promise.allSettled(pendingDigests);
  }
}
function harness(overrides = {}) {
  let mono = 0, sequence = 0, nextTimer = 0, owner = structuredClone(binding), stopped = 0, releases = 0;
  const timers = new Map(), events = [], saves = [], outputs = [], frames = [];
  const timer = { monotonicNow: () => mono,
    set: (callback, delay) => { const id = ++nextTimer; timers.set(id, { callback, due: mono + delay }); return id; },
    clear: (id) => timers.delete(id) };
  const makeFrame = () => {
    const capturedAt = new Date(base + mono).toISOString();
    return { image: new Blob([new Uint8Array([255,216,1,2,3,255,217])], { type: "image/jpeg" }), capturedAt,
      reading: { capturedAt, clockSyncId: null, clockUncertaintyMs: null, generation: "fixture-axis", observedMonotonicMs: mono },
      width: 640, height: 480 };
  };
  const ports = { clock: { now: () => base + mono }, timer, currentBinding: () => owner,
    nextId: () => `id-${++sequence}`,
    camera: { capture: async () => { const f = makeFrame(); frames.push(f); return f; }, stop: () => { stopped++; } },
    locks: { tryAcquire: async () => { let released = false; return { release() { if (!released) releases++; released = true; } }; } },
    store: { save: async (v) => { saves.push(v); return { status: "failed", reason: "storage_full", ref: null }; } },
    consume: async (value) => { outputs.push(value); }, onEvent: (v) => events.push(v), ...overrides };
  const producer = new StudyCaptureProducer(ports);
  const advance = async (duration, late = false) => {
    const end = mono + duration;
    if (late) mono = end;
    for (;;) {
      const next = [...timers].sort((a,b) => a[1].due - b[1].due)[0];
      if (!next || next[1].due > end) break;
      const [id,t] = next; timers.delete(id); mono = Math.max(mono,t.due); t.callback(); await flush();
    }
    mono = end; await flush();
  };
  return { ports, producer, advance, events, saves, outputs, frames, timers, makeFrame,
    setBinding(v) { owner = v; }, get stopped() { return stopped; }, get releases() { return releases; } };
}

test("20-second cadence uses every actual image, exact stored bytes, raw SHA256, unverified clock", async () => {
  const h = harness(); assert.equal(await h.producer.start(run), true); await flush();
  await h.advance(60_000);
  assert.equal(h.outputs.length, 4); assert.equal(h.saves.length, 4);
  for (let i=0;i<4;i++) {
    const out=h.outputs[i], saved=h.saves[i];
    assert.equal(out.image,h.frames[i].image);
    assert.deepEqual(saved.bytes,new Uint8Array(await out.image.arrayBuffer()));
    assert.equal(out.capture.imageRef.contentHash,createHash("sha256").update(saved.bytes).digest("hex"));
    assert.equal(out.capture.analysisSlotId,`slot-a_${i}`);
    assert.equal(out.capture.captureSequence,i);
    assert.equal(out.capture.clockSyncId,null); assert.equal(saved.captureTimeTrust,"unverified");
    assert.equal(out.local.reason,"storage_full");
  }
  h.producer.stop(); assert.equal(h.releases,1); assert.equal(h.timers.size,0);
});

test("explicit 60-second policy has no hidden 20-second default", async () => {
  const h=harness(); const input=structuredClone(run); input.policy.cadenceMs=60_000;
  await h.producer.start(input); await flush(); await h.advance(59_999);
  assert.equal(h.outputs.length,1); await h.advance(1); assert.equal(h.outputs.length,2); h.producer.stop();
});

test("duplicate start coalesces; second tab lock denial starts no capture", async () => {
  const h=harness(); await h.producer.start(run); assert.equal(await h.producer.start(run),false);
  await flush(); assert.equal(h.outputs.length,1); h.producer.stop();
  const other=harness({locks:{tryAcquire:async()=>null}});
  assert.equal(await other.producer.start(run),false); assert.equal(other.frames.length,0);
  assert.equal(other.producer.getSnapshot().issue,"controlled_elsewhere");
});

test("input mutation cannot change the original session, cadence or policy", async () => {
  const h=harness(); const input=structuredClone(run); await h.producer.start(input);
  input.binding.studentId="student-b"; input.policy.cadenceMs=1; input.storagePolicy.retentionDays=1;
  await flush(); await h.advance(20_000);
  assert.equal(h.outputs.length,2); assert.equal(h.outputs[1].capture.studentId,"student-a");
  assert.equal(h.saves[1].policy.retentionDays,7); h.producer.stop();
});

test("busy processing skips due captures without creating a growing queue", async () => {
  const gate=deferred(); const h=harness({consume:async()=>gate.promise});
  const input=structuredClone(run); input.policy.processingTimeoutMs=200_000;
  await h.producer.start(input); await flush(); await h.advance(60_000);
  assert.equal(h.frames.length,1);
  assert.equal(h.events.filter(e=>e.kind==="slot_skipped"&&e.reason==="busy").length,3);
  gate.resolve(); await flush(); await h.advance(20_000); assert.equal(h.frames.length,2); h.producer.stop();
});

test("timer suspension records a compact skipped range and never catches up by recapturing", async () => {
  const h=harness(); await h.producer.start(run); await flush(); await h.advance(2_000_000,true);
  assert.equal(h.frames.length,2);
  const skipped=h.events.filter(e=>e.kind==="slot_skipped");
  assert.equal(skipped.length,1); assert.equal(skipped[0].firstOrdinal,1); assert.equal(skipped[0].count,99);
  assert.equal(h.outputs[1].capture.analysisSlotId,"slot-a_100"); h.producer.stop();
});

test("capture outside allowed lateness is explicitly skipped", async () => {
  const h=harness(); await h.producer.start(run); await flush(); await h.advance(21_000,true);
  assert.equal(h.frames.length,1); assert.equal(h.events.at(-1).reason,"late");
  await h.advance(19_000); assert.equal(h.frames.length,2); h.producer.stop();
});

test("session changes while waiting for a lock release it and never start a camera", async () => {
  const gate=deferred(); let released=0;
  const h=harness({locks:{tryAcquire:()=>gate.promise}}); const pending=h.producer.start(run);
  h.setBinding({...binding,studentId:"student-b"}); gate.resolve({release(){released++;}});
  assert.equal(await pending,false); assert.equal(released>=1,true); assert.equal(h.frames.length,0);
});

test("late camera response after student switch is never stored or forwarded", async () => {
  const gate=deferred(); const h=harness({camera:{capture:()=>gate.promise,stop(){}}});
  await h.producer.start(run); h.setBinding({...binding,studentId:"student-b"});
  gate.resolve(h.makeFrame()); await flush(); assert.equal(h.saves.length,0); assert.equal(h.outputs.length,0);
  await h.advance(20_000); assert.equal(h.producer.getSnapshot().phase,"stopped");
});

test("pause during an unabortable write retains lease until old write ends, without forwarding", async () => {
  const gate=deferred(); const h=harness({store:{save:()=>gate.promise}});
  await h.producer.start(run); await flush(); h.producer.stop("session_changed");
  assert.equal(h.releases,0); assert.equal(await h.producer.start({...run,captureStreamId:"stream-b"}),false);
  gate.resolve({status:"failed",reason:"cancelled",ref:null}); await flush();
  assert.equal(h.releases,1); assert.equal(h.outputs.length,0);
});

test("hung pipeline times out visibly, starts no new work, and releases only after settling", async () => {
  const gate=deferred(); const h=harness({consume:()=>gate.promise});
  await h.producer.start(run); await flush(); await h.advance(10_000);
  assert.equal(h.producer.getSnapshot().issue,"processing_timeout"); assert.equal(h.releases,0);
  await h.advance(60_000); assert.equal(h.frames.length,1);
  assert.equal(await h.producer.start(run),false); gate.resolve(); await flush(); assert.equal(h.releases,1);
});

test("camera permission wait timeout stops, and late completion cannot resume capture", async () => {
  const gate=deferred(); const h=harness({camera:{capture:()=>gate.promise,stop(){}}});
  await h.producer.start(run); await h.advance(5_000); assert.equal(h.producer.getSnapshot().issue,"camera_timeout");
  gate.resolve(h.makeFrame()); await flush(); assert.equal(h.outputs.length,0); assert.equal(h.releases,1);
});

test("storage dependency failure still forwards the immutable photo for analysis", async () => {
  const h=harness({store:{save:async()=>{throw new Error("private file path");}}});
  await h.producer.start(run); await flush(); assert.equal(h.outputs.length,1);
  assert.deepEqual(h.outputs[0].local,{status:"failed",reason:"storage_error",ref:null}); h.producer.stop();
});

test("invalid frame is a camera error, not a fabricated observation", async () => {
  const h=harness({camera:{capture:async()=>({image:new Blob([]),capturedAt:"bad",width:0,height:0}),stop(){}}});
  await h.producer.start(run); await flush(); assert.equal(h.saves.length,0);
  assert.equal(h.events.at(-1).reason,"camera_error"); h.producer.stop();
});

test("telemetry sink failure stops capture and releases the lease", async () => {
  const h=harness({onEvent(){throw new Error("disk failure");}});
  assert.equal(await h.producer.start(run),false); assert.equal(h.frames.length,0);
  assert.equal(h.releases,1); assert.equal(h.producer.getSnapshot().issue,"event_sink_failed");
});

test("invalid policies and unconfirmed sessions cannot schedule work", async () => {
  for (const change of [r=>r.policy.cadenceMs=0,r=>r.policy.maxLatenessMs=20_000,r=>r.policy.mimeType=["image/jpeg"],
    r=>r.storagePolicy.retentionDays=30,r=>r.binding.sessionRevision=0]) {
    const h=harness(),v=structuredClone(run); change(v); assert.equal(await h.producer.start(v),false); assert.equal(h.frames.length,0);
  }
  const h=harness(); h.setBinding(null); assert.equal(await h.producer.start(run),false);
});

test("session subscription immediately interrupts active capture on pause without waiting a cadence", async () => {
  const h=harness(); let listener;
  const session={subscribe(fn){listener=fn;return()=>{listener=null;};},captureBinding:()=>h.ports.currentBinding()};
  const unbind=bindCaptureLifecycle(h.producer,session,()=>binding);
  await h.producer.start(run); await flush(); h.setBinding(null); listener();
  assert.equal(h.producer.getSnapshot().phase,"stopped"); assert.equal(h.timers.size,0); unbind(); assert.equal(listener,null);
});

test("unavailable camera errors stop the run with an explicit reason and no repeated failures", async () => {
  for (const code of ["not_ready", "interrupted", "device_missing", "permission_denied", "device_busy", "unsupported", "invalid_input"]) {
    let attempts = 0;
    const h = harness({ camera: { capture: async () => { attempts++; throw new BrowserCameraError(code); }, stop() {} } });
    await h.producer.start(run); await flush();
    assert.equal(h.producer.getSnapshot().phase, "stopped");
    assert.equal(h.producer.getSnapshot().issue, `camera_${code}`);
    assert.equal(h.releases, 1); assert.equal(h.timers.size, 0);
    assert.equal(h.events.filter(e => e.kind === "slot_skipped").length, 1);
    assert.equal(h.events.find(e => e.kind === "interrupted").reason, `camera_${code}`);
    await h.advance(60_000); assert.equal(attempts, 1); assert.equal(h.saves.length, 0);
  }
});

test("one encoding failure skips that observation and the next frame can recover", async () => {
  let attempts = 0;
  const h = harness({ camera: { capture: async () => {
    if (++attempts === 1) throw new BrowserCameraError("capture_failed");
    return h.makeFrame();
  }, stop() {} } });
  await h.producer.start(run); await flush();
  assert.equal(h.producer.getSnapshot().phase, "running");
  assert.equal(h.events.at(-1).reason, "camera_error");
  await h.advance(20_000);
  assert.equal(h.outputs.length, 1); assert.equal(h.outputs[0].capture.analysisSlotId, "slot-a_1");
  assert.equal(h.producer.getSnapshot().issue, null); h.producer.stop();
});

test("frame uncertainty is forwarded but local evidence is not declared server verified", async () => {
  const h = harness({ camera: { capture: async () => {
    const frame = h.makeFrame(); frame.reading.clockSyncId = "sync-at-pixels"; frame.reading.clockUncertaintyMs = 42.125;
    return frame;
  }, stop() {} } });
  await h.producer.start(run); await flush();
  assert.equal(h.outputs.length, 1); assert.equal(h.outputs[0].capture.clockSyncId, "sync-at-pixels");
  assert.equal(h.outputs[0].capture.clockUncertaintyMs, 42.125); assert.equal(h.saves[0].captureTimeTrust, "unverified");
  assert.equal(h.saves[0].policy.retentionDays, 7); h.producer.stop();
});

test("reading and Blob are snapshotted before asynchronous hashing and storage", async () => {
  const bytesGate = deferred(); let original;
  class DelayedBlob extends Blob { arrayBuffer() { return bytesGate.promise; } }
  const h = harness({ camera: { capture: async () => {
    original = h.makeFrame(); original.image = new DelayedBlob(["original"], { type: "image/jpeg" });
    original.reading.clockSyncId = "sync-original"; original.reading.clockUncertaintyMs = 9.25;
    return original;
  }, stop() {} } });
  await h.producer.start(run); await flush(); const originalImage = original.image; const atPixels = original.capturedAt;
  original.reading.clockSyncId = "sync-new"; original.reading.clockUncertaintyMs = 500;
  original.reading.capturedAt = new Date(base + 60_000).toISOString(); original.capturedAt = original.reading.capturedAt;
  original.image = new Blob(["replacement"], { type: "image/jpeg" });
  bytesGate.resolve(new TextEncoder().encode("original").buffer); await flush();
  assert.equal(h.outputs.length, 1); const output = h.outputs[0];
  assert.equal(output.capture.capturedAt, atPixels); assert.equal(output.capture.clockSyncId, "sync-original");
  assert.equal(output.capture.clockUncertaintyMs, 9.25); assert.equal(output.image, originalImage);
  assert.equal(output.capture.imageRef.contentHash, createHash("sha256").update("original").digest("hex"));
  assert.equal(h.saves[0].capture.capturedAt, atPixels); h.producer.stop();
});

test("missing, contradictory and private reading metadata is skipped instead of silently repaired", async () => {
  for (const change of [frame => { delete frame.reading; }, frame => { frame.reading.capturedAt = new Date(base + 1).toISOString(); },
    frame => { frame.reading.clockSyncId = "sync"; }, frame => { frame.reading.observedMonotonicMs = Infinity; },
    frame => { frame.reading.localPath = "private"; }]) {
    const h = harness({ camera: { capture: async () => { const frame = h.makeFrame(); change(frame); return frame; }, stop() {} } });
    await h.producer.start(run); await flush();
    assert.equal(h.saves.length, 0); assert.equal(h.outputs.length, 0);
    assert.equal(h.events.at(-1).reason, "camera_error"); h.producer.stop();
  }
});

test("frame port properties are sampled once before validation and byte hashing", async () => {
  let imageReads = 0, readingReads = 0; const image = new Blob(["sampled-once"], { type: "image/jpeg" });
  const h = harness({ camera: { capture: async () => {
    const frame = h.makeFrame(); const reading = { ...frame.reading, clockSyncId: "sync-once", clockUncertaintyMs: 3.125 };
    Object.defineProperty(frame, "image", { get() { imageReads++; return imageReads === 1 ? image : new Blob(["wrong"], { type: "image/jpeg" }); } });
    Object.defineProperty(frame, "reading", { get() { readingReads++; return readingReads === 1 ? reading : null; } });
    return frame;
  }, stop() {} } });
  await h.producer.start(run); await flush();
  assert.equal(imageReads, 1); assert.equal(readingReads, 1); assert.equal(h.outputs.length, 1);
  assert.equal(h.outputs[0].image, image); assert.equal(h.outputs[0].capture.clockSyncId, "sync-once");
  assert.equal(h.outputs[0].capture.imageRef.contentHash, createHash("sha256").update("sampled-once").digest("hex")); h.producer.stop();
});

function planLifecycle(h, overrides = {}) {
  return {
    current: () => true,
    readTime: () => {
      const mono = h.ports.timer.monotonicNow();
      return { capturedAt: new Date(base + 3000 + mono).toISOString(), clockSyncId: "receipt", clockUncertaintyMs: 2,
        generation: "old-axis", observedMonotonicMs: mono };
    },
    recordStart: async () => {}, recordStop: async () => {}, ...overrides,
  };
}

test("durable START gates the first frame and anchors slots to the original calibrated time", async () => {
  const h = harness(), commit = deferred(), starts = [];
  const plan = planLifecycle(h, { recordStart: reading => { starts.push(reading); return commit.promise; } });
  const starting = h.producer.start(run, plan);
  await flush();
  assert.equal(h.producer.getSnapshot().phase, "acquiring");
  assert.equal(h.frames.length, 0);
  assert.equal(await h.producer.start(run, plan), false);
  await h.advance(100);
  commit.resolve();
  assert.equal(await starting, true);
  await flush();
  assert.equal(h.outputs[0].scheduledAt, starts[0].capturedAt);
  assert.equal(h.outputs[0].capture.analysisSlotId, "slot-a_0");
  h.producer.stop(); await h.producer.whenPlanSettled();
});

test("failed START saves no frames, emits no STOP, and permits a new plan", async () => {
  const h = harness(), stops = [];
  const failed = planLifecycle(h, { recordStart: async () => { throw Error("storage"); }, recordStop: async (...args) => { stops.push(args); } });
  assert.equal(await h.producer.start(run, failed), false);
  assert.equal(h.producer.getSnapshot().issue, "plan_start_failed");
  assert.equal(h.frames.length, 0);
  assert.equal(h.stopped, 1);
  assert.equal(h.releases, 1);
  assert.deepEqual(stops, []);
  assert.equal(await h.producer.start({ ...run, slotIdPrefix: "new-plan" }, planLifecycle(h)), true);
  h.producer.stop(); await h.producer.whenPlanSettled(); await flush();
});

test("STOP aborts camera before pending START commits and keeps the old clock and lease through STOP", async () => {
  let reset = false;
  const h = harness({ camera: { capture: async () => { assert.fail("stopped before any frame"); }, stop() { reset = true; } } });
  const startCommit = deferred(), stopCommit = deferred(), endpoints = [];
  const plan = planLifecycle(h, { recordStart: () => startCommit.promise, recordStop: (reading, reason) => {
    endpoints.push({ reading, reason }); return stopCommit.promise;
  } });
  const readTime = plan.readTime;
  plan.readTime = () => { assert.equal(reset, false); return readTime(); };
  const pending = h.producer.start(run, plan);
  await h.advance(300);
  h.setBinding({ ...binding, studentId: "replacement" });
  h.producer.stop("workspace_changed");
  assert.equal(reset, true);
  assert.deepEqual(endpoints, []);
  assert.equal(h.releases, 0);
  startCommit.resolve();
  assert.equal(await pending, false);
  assert.equal(endpoints.length, 1);
  assert.equal(endpoints[0].reason, "workspace_changed");
  assert.equal(endpoints[0].reading.generation, "old-axis");
  assert.equal(endpoints[0].reading.observedMonotonicMs, 300);
  assert.equal(h.releases, 0);
  stopCommit.resolve();
  await h.producer.whenPlanSettled();
  assert.equal(h.releases, 1);
});

test("loss of calibration while START commits leaves the STOP time unverified and captures no frame", async () => {
  const h = harness(), commit = deferred(), endpoints = [];
  const plan = planLifecycle(h, { recordStart: () => commit.promise, recordStop: async (...args) => { endpoints.push(args); } });
  const calibrated = plan.readTime;
  const starting = h.producer.start(run, plan);
  await flush();
  plan.readTime = () => ({ ...calibrated(), generation: "new-axis", clockSyncId: null, clockUncertaintyMs: null });
  commit.resolve();
  assert.equal(await starting, false);
  await h.producer.whenPlanSettled();
  assert.equal(h.frames.length, 0);
  assert.equal(endpoints[0][0].clockSyncId, null);
  assert.equal(endpoints[0][1], "plan_clock_unavailable");
});

test("seal watermark waits for the due timer and for its real capture/consume drain",async()=>{
 const pending=deferred();const h=harness({consume:async value=>{h.outputs.push(value);if(value.capture.analysisSlotId==="slot-a_1")await pending.promise;}});
 await h.producer.start(run);await flush();assert.equal(h.producer.getSnapshot().inFlight,false);
 assert.equal(h.producer.settledThrough("slot-a",new Date(base+20_001).toISOString()),false,"an idle producer still has a due ordinal that its timer has not processed");
 await h.advance(20_000);assert.equal(h.producer.getSnapshot().inFlight,true);assert.equal(h.producer.settledThrough("slot-a",new Date(base+20_001).toISOString()),false,"nextOrdinal moved, but the frame has not committed");
 pending.resolve();await flush();assert.equal(h.producer.settledThrough("slot-a",new Date(base+20_001).toISOString()),true);assert.equal(h.producer.settledThrough("another-plan",new Date(base+20_001).toISOString()),false);h.producer.stop();await h.producer.whenWorkSettled();
});
test("STOP settlement alone cannot attest an unabortable file write; work drain retains that barrier",async()=>{
 const save=deferred();const h=harness({store:{save:async()=>save.promise}});await h.producer.start(run);await flush();assert.equal(h.producer.getSnapshot().inFlight,true);
 h.producer.stop();await h.producer.whenPlanSettled();assert.equal(h.producer.settledThrough("slot-a",new Date(base+20_000).toISOString()),false);
 let drained=false;const done=h.producer.whenWorkSettled().then(()=>{drained=true;});await flush();assert.equal(drained,false);save.resolve({status:"failed",reason:"storage_full",ref:null});await done;
 assert.equal(h.producer.settledThrough("slot-a",new Date(base+20_000).toISOString()),true);assert.equal(h.outputs.length,0);
});
