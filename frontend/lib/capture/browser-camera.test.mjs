import assert from "node:assert/strict";
import { test } from "node:test";
import { setImmediate } from "node:timers";
import { createBrowserCamera, BrowserCameraError } from "./browser-camera.ts";

const { AbortController, Blob, DOMException, EventTarget, Event } = globalThis;

const tick = () => new Promise((resolve) => setImmediate(resolve));
const deferred = () => {
  let resolve, reject;
  const promise = new Promise((ok, bad) => { resolve = ok; reject = bad; });
  return { promise, resolve, reject };
};
const failure = (code) => (error) => error instanceof BrowserCameraError && error.code === code && error.message === code;
class Track extends EventTarget {
  readyState = "live";
  enabled = true;
  muted = false;
  stops = 0;
  constructor(kind = "video") { super(); this.kind = kind; }
  stop() { this.stops += 1; this.readyState = "ended"; }
  end() { this.readyState = "ended"; this.dispatchEvent(new Event("ended")); }
}
function streamFixture(tracks = [new Track()]) {
  return {
    tracks,
    getTracks: () => tracks,
    getVideoTracks: () => tracks.filter((t) => t.kind === "video"),
    getAudioTracks: () => tracks.filter((t) => t.kind === "audio"),
  };
}
class Video extends EventTarget {
  srcObject = null;
  readyState = 4;
  videoWidth = 1280;
  videoHeight = 720;
  muted = false;
  playsInline = false;
  playCalls = 0;
  pauseCalls = 0;
  playResult = Promise.resolve();
  play() { this.playCalls += 1; return this.playResult; }
  pause() { this.pauseCalls += 1; }
}
function fixture(overrides = {}) {
  const stream = streamFixture();
  const video = new Video();
  const calls = [];
  const canvases = [];
  let now = Date.parse("2026-11-03T10:00:00.000Z");
  const options = {
    video,
    mimeType: "image/jpeg", jpegQuality: 0.8, width: 640, height: 480,
    clock: { now: () => now },
    mediaDevices: { getUserMedia(constraints) { calls.push(constraints); return Promise.resolve(stream); } },
    createCanvas() {
      const draws = [];
      const canvas = {
        width: 0, height: 0, draws,
        getContext: () => ({ drawImage: (...args) => draws.push(args) }),
        toBlob(callback, type, quality) { canvas.encoded = { type, quality }; callback(new Blob(["captured-original"], { type })); },
      };
      canvases.push(canvas);
      return canvas;
    },
    ...overrides,
  };
  return { camera: createBrowserCamera(options), options, video: options.video, stream, calls, canvases, setNow: (v) => { now = v; } };
}

test("construction is inert; start requests video only, attaches muted inline preview", async () => {
  const f = fixture();
  assert.equal(f.calls.length, 0);
  assert.deepEqual(f.camera.getState(), { status: "idle", failure: null });
  await f.camera.start();
  assert.deepEqual(f.calls, [{ audio: false, video: { width: { ideal: 640 }, height: { ideal: 480 } } }]);
  assert.equal(f.video.srcObject, f.stream);
  assert.equal(f.video.muted, true);
  assert.equal(f.video.playsInline, true);
  assert.equal(f.camera.getState().status, "ready");
  await f.camera.start();
  assert.equal(f.calls.length, 1);
  f.camera.stop();
  assert.equal(f.video.srcObject, null);
  assert.equal(f.stream.tracks[0].stops, 1);
});

test("capture returns one immutable encoded image, preserves aspect ratio and frees pixels", async () => {
  const f = fixture(); await f.camera.start();
  const frame = await f.camera.capture(new AbortController().signal);
  assert.equal(await frame.image.text(), "captured-original");
  assert.equal(frame.image.type, "image/jpeg");
  assert.equal(frame.capturedAt, "2026-11-03T10:00:00.000Z");
  assert.equal(frame.width, 640); assert.equal(frame.height, 360);
  assert.equal(Object.isFrozen(frame), true);
  assert.equal(Object.isFrozen(frame.reading), true);
  assert.equal(frame.reading.capturedAt, frame.capturedAt);
  assert.equal(frame.reading.clockSyncId, null); assert.equal(frame.reading.clockUncertaintyMs, null);
  assert.deepEqual(f.canvases[0].draws[0], [f.video, 0, 0, 640, 360]);
  assert.deepEqual(f.canvases[0].encoded, { type: "image/jpeg", quality: 0.8 });
  assert.equal(f.canvases[0].width, 0); assert.equal(f.canvases[0].height, 0);
  f.camera.stop();
});

test("timestamp is fixed at drawing, not delayed encoding completion", async () => {
  let encode;
  const f = fixture({ createCanvas: () => ({ width: 0, height: 0,
    getContext: () => ({ drawImage() {} }), toBlob(callback) { encode = callback; } }) });
  await f.camera.start();
  const pending = f.camera.capture(new AbortController().signal);
  f.setNow(Date.parse("2026-11-03T11:00:00.000Z"));
  encode(new Blob(["one"], { type: "image/jpeg" }));
  assert.equal((await pending).capturedAt, "2026-11-03T10:00:00.000Z");
  f.camera.stop();
});

test("stopped and not-yet-ready cameras never produce frames", async () => {
  const f = fixture();
  await assert.rejects(f.camera.capture(new AbortController().signal), failure("not_ready"));
  await f.camera.start(); f.camera.stop();
  await assert.rejects(f.camera.capture(new AbortController().signal), failure("not_ready"));
  assert.equal(f.canvases.length, 0);
});

test("ignored permission request can be cancelled; any late stream is released", async () => {
  const permission = deferred();
  const f = fixture({ mediaDevices: { getUserMedia: () => permission.promise } });
  const signal = new AbortController();
  const pending = f.camera.start(signal.signal);
  signal.abort();
  await assert.rejects(pending, failure("cancelled"));
  const late = streamFixture(); permission.resolve(late); await tick();
  assert.equal(late.tracks[0].stops, 1);
  assert.equal(f.video.srcObject, null);
  assert.equal(f.camera.getState().status, "idle");
});

test("stop invalidates permission generation so an old response cannot replace the new camera", async () => {
  const old = deferred(); const newer = streamFixture(); let requests = 0;
  const f = fixture({ mediaDevices: { getUserMedia: () => (++requests === 1 ? old.promise : Promise.resolve(newer)) } });
  const first = f.camera.start(); f.camera.stop();
  await assert.rejects(first, failure("cancelled"));
  await f.camera.start();
  const late = streamFixture(); old.resolve(late); await tick();
  assert.equal(late.tracks[0].stops, 1);
  assert.equal(f.video.srcObject, newer);
  assert.equal(f.camera.getState().status, "ready");
  f.camera.stop();
});

test("duplicate pending start never creates a second permission request", async () => {
  const permission = deferred(); let count = 0;
  const f = fixture({ mediaDevices: { getUserMedia: () => { count += 1; return permission.promise; } } });
  const pending = f.camera.start();
  await assert.rejects(f.camera.start(), failure("not_ready"));
  assert.equal(count, 1);
  f.camera.stop(); await assert.rejects(pending, failure("cancelled"));
  permission.resolve(streamFixture()); await tick();
});

test("pre-aborted start and capture perform no new camera work", async () => {
  const f = fixture(); const abort = new AbortController(); abort.abort();
  await assert.rejects(f.camera.start(abort.signal), failure("cancelled"));
  assert.equal(f.calls.length, 0);
  await f.camera.start();
  await assert.rejects(f.camera.capture(abort.signal), failure("cancelled"));
  assert.equal(f.canvases.length, 0); f.camera.stop();
});

test("device-ended and mute interruptions stop tracks and disallow stale frames", async () => {
  for (const event of ["ended", "mute"]) {
    const f = fixture(); await f.camera.start();
    f.stream.tracks[0].dispatchEvent(new Event(event));
    assert.equal(f.camera.getState().status, "interrupted");
    assert.equal(f.video.srcObject, null);
    assert.equal(f.stream.tracks[0].stops, 1);
    await assert.rejects(f.camera.capture(new AbortController().signal), failure("not_ready"));
  }
});

test("late encode after stop is discarded and backing pixels are cleared", async () => {
  let encode;
  const canvas = { width: 0, height: 0, getContext: () => ({ drawImage() {} }), toBlob(callback) { encode = callback; } };
  const f = fixture({ createCanvas: () => canvas }); await f.camera.start();
  const pending = f.camera.capture(new AbortController().signal); f.camera.stop();
  await assert.rejects(pending, failure("cancelled"));
  assert.equal(canvas.width, 0); assert.equal(canvas.height, 0);
  encode(new Blob(["late"], { type: "image/jpeg" })); await tick();
  assert.equal(f.camera.getState().status, "idle");
});

test("hung encoding cancels without stopping a healthy camera and simultaneous captures are bounded", async () => {
  const f = fixture({ createCanvas: () => ({ width: 0, height: 0, getContext: () => ({ drawImage() {} }), toBlob() {} }) });
  await f.camera.start(); const abort = new AbortController();
  const pending = f.camera.capture(abort.signal);
  await assert.rejects(f.camera.capture(new AbortController().signal), failure("not_ready"));
  abort.abort(); await assert.rejects(pending, failure("cancelled"));
  assert.equal(f.camera.getState().status, "ready"); f.camera.stop();
});

test("MIME fallback, empty output, null output and tainted canvas fail closed", async () => {
  for (const value of [new Blob(["wrong"], { type: "image/png" }), new Blob([], { type: "image/jpeg" }), null, new Error("private path")]) {
    const canvas = { width: 0, height: 0, getContext: () => ({ drawImage() {} }),
      toBlob(callback) { if (value instanceof Error) throw value; callback(value); } };
    const f = fixture({ createCanvas: () => canvas }); await f.camera.start();
    await assert.rejects(f.camera.capture(new AbortController().signal), failure("capture_failed"));
    assert.equal(canvas.width, 0); f.camera.stop();
  }
});

test("permission/device failures are sanitized and failed play releases the granted stream", async () => {
  for (const [name, expected] of [["NotAllowedError", "permission_denied"], ["NotFoundError", "device_missing"], ["NotReadableError", "device_busy"], ["Unknown", "capture_failed"]]) {
    const f = fixture({ mediaDevices: { getUserMedia: () => Promise.reject(new DOMException("private path", name)) } });
    await assert.rejects(f.camera.start(), failure(expected));
    assert.deepEqual(f.camera.getState(), { status: "error", failure: expected });
  }
  const f = fixture(); f.video.playResult = Promise.reject(new Error("play failed"));
  await assert.rejects(f.camera.start(), failure("capture_failed"));
  assert.equal(f.stream.tracks[0].stops, 1); assert.equal(f.video.srcObject, null);
});

test("awaits a decoded video frame and can cancel a never-ready preview", async () => {
  const f = fixture(); f.video.readyState = 1;
  const pending = f.camera.start(); await tick();
  assert.equal(f.camera.getState().status, "starting");
  f.video.readyState = 2; f.video.dispatchEvent(new Event("loadeddata")); await pending;
  f.camera.stop();
  const g = fixture(); g.video.readyState = 1;
  const waiting = g.camera.start(); await tick(); g.camera.stop();
  await assert.rejects(waiting, failure("cancelled"));
  assert.equal(g.stream.tracks[0].stops, 1);
});

test("unexpected audio tracks are stopped and external srcObject is not destroyed", async () => {
  const audio = new Track("audio"); const stream = streamFixture([new Track(), audio]);
  const f = fixture({ mediaDevices: { getUserMedia: () => Promise.resolve(stream) } });
  await f.camera.start(); assert.equal(audio.stops, 1);
  const foreign = streamFixture(); f.video.srcObject = foreign;
  await assert.rejects(f.camera.capture(new AbortController().signal), failure("not_ready"));
  f.camera.stop();
  assert.equal(f.video.srcObject, foreign);
  assert.equal(foreign.tracks[0].stops, 0);
  assert.equal(stream.tracks[0].stops, 1);
});

test("invalid explicit encoding settings fail before requesting permission", () => {
  for (const change of [{ width: 0 }, { width: 8193 }, { height: NaN }, { jpegQuality: 1.01 }, { mimeType: "image/gif" }])
    assert.throws(() => fixture(change), failure("invalid_input"));
});

test("start cancellation after readiness does not revoke the active camera", async () => {
  const f = fixture(); const abort = new AbortController();
  await f.camera.start(abort.signal); abort.abort();
  assert.equal(f.camera.getState().status, "ready");
  assert.equal(f.stream.tracks[0].stops, 0);
  assert.equal((await f.camera.capture(new AbortController().signal)).image.type, "image/jpeg");
  f.camera.stop();
});

test("stop cancels stalled play and ignores its late completion", async () => {
  const playing = deferred(); const f = fixture(); f.video.playResult = playing.promise;
  const pending = f.camera.start(); await tick();
  assert.equal(f.video.srcObject, f.stream);
  f.camera.stop(); await assert.rejects(pending, failure("cancelled"));
  playing.resolve(); await tick();
  assert.equal(f.camera.getState().status, "idle");
  assert.equal(f.video.srcObject, null); assert.equal(f.stream.tracks[0].stops, 1);
});

test("already decoded video waits for initially muted source to unmute", async () => {
  const stream = streamFixture(); stream.tracks[0].muted = true;
  const f = fixture({ mediaDevices: { getUserMedia: () => Promise.resolve(stream) } });
  const pending = f.camera.start(); await tick();
  assert.equal(f.camera.getState().status, "starting");
  stream.tracks[0].muted = false; stream.tracks[0].dispatchEvent(new Event("unmute"));
  await pending; assert.equal(f.camera.getState().status, "ready"); f.camera.stop();
});

test("external track.stop without ended event is detected by state read", async () => {
  const f = fixture(); await f.camera.start();
  f.stream.tracks[0].stop();
  assert.equal(f.camera.getState().status, "interrupted");
  assert.equal(f.video.srcObject, null);
  await assert.rejects(f.camera.capture(new AbortController().signal), failure("not_ready"));
});

test("invalid or expanded-year camera clocks cannot produce misleading capture timestamps", async () => {
  for (const now of [NaN, Infinity, 8.64e15]) {
    const f = fixture(); await f.camera.start(); f.setNow(now);
    await assert.rejects(f.camera.capture(new AbortController().signal), failure("capture_failed"));
    assert.equal(f.canvases[0].width, 0); f.camera.stop();
  }
});

test("camera subscribers observe interruption immediately and cannot prevent cleanup", async () => {
  const f = fixture(); const states = [];
  const unsubscribe = f.camera.subscribe(() => states.push(f.camera.getState().status));
  const removeBroken = f.camera.subscribe(() => { throw new Error("UI failure"); });
  await f.camera.start(); f.stream.tracks[0].end();
  assert.equal(states.at(-1), "interrupted");
  assert.equal(f.video.srcObject, null); assert.equal(f.stream.tracks[0].stops, 1);
  unsubscribe(); removeBroken(); f.camera.stop();
  assert.equal(states.at(-1), "interrupted");
});

test("device interruption during encode is distinct from a user cancellation", async () => {
  const f = fixture({ createCanvas: () => ({ width: 0, height: 0, getContext: () => ({ drawImage() {} }), toBlob() {} }) });
  await f.camera.start();
  const pending = f.camera.capture(new AbortController().signal);
  f.stream.tracks[0].end();
  await assert.rejects(pending, failure("interrupted"));
  assert.equal(f.camera.getState().status, "interrupted");
});

const knownReading = () => ({ capturedAt: "2026-11-03T10:00:00.000Z", clockSyncId: "sync-original",
  clockUncertaintyMs: 12.25, generation: "axis-original", observedMonotonicMs: 100.5 });

test("one original reading stays with pixels through profile replacement and delayed encoding", async () => {
  let encode, reads = 0, mono = 101;
  const original = knownReading(); let current = original;
  const reader = { frameTimingBudgetMs: 2, read() { reads++; return current; }, monotonicNow: () => mono };
  const f = fixture({ timeReader: reader, createCanvas: () => ({ width: 0, height: 0,
    getContext: () => ({ drawImage() {} }), toBlob(callback) { encode = callback; } }) });
  await f.camera.start(); const pending = f.camera.capture(new AbortController().signal);
  original.clockSyncId = "mutated-old-object";
  current = { ...knownReading(), capturedAt: "2026-11-03T11:00:00.000Z", clockSyncId: "sync-new", generation: "axis-new" };
  mono = 99_000; f.setNow(Date.parse(current.capturedAt));
  encode(new Blob(["original-pixels"], { type: "image/jpeg" }));
  const frame = await pending;
  assert.equal(reads, 1); assert.equal(frame.capturedAt, "2026-11-03T10:00:00.000Z");
  assert.deepEqual(frame.reading, knownReading()); assert.equal(await frame.image.text(), "original-pixels");
  assert.throws(() => { frame.reading.clockSyncId = "rewrite"; }, TypeError); f.camera.stop();
});

test("draw budget is inclusive and overruns downgrade only the original synchronization claim", async () => {
  for (const [finished, synced] of [[102.5,true],[102.5001,false],[100.49,false],[NaN,false],[Infinity,false]]) {
    let drawn = false;
    const sample = knownReading(); const reader = { frameTimingBudgetMs: 2,
      read: () => sample, monotonicNow: () => { assert.equal(drawn, true); return finished; } };
    const f = fixture({ timeReader: reader, createCanvas: () => ({ width: 0, height: 0,
      getContext: () => ({ drawImage() { drawn = true; } }), toBlob(callback) { callback(new Blob(["pixels"], { type: "image/jpeg" })); } }) });
    await f.camera.start(); const frame = await f.camera.capture(new AbortController().signal);
    assert.equal(frame.reading.clockSyncId, synced ? "sync-original" : null);
    assert.equal(frame.reading.clockUncertaintyMs, synced ? 12.25 : null);
    assert.equal(frame.capturedAt, sample.capturedAt); assert.equal(frame.reading.generation, sample.generation);
    assert.equal(sample.clockSyncId, "sync-original"); f.camera.stop();
  }
});

test("invalid reader results cannot draw a photograph with invented metadata", async () => {
  for (const sample of [null, { ...knownReading(), clockUncertaintyMs: null }, { ...knownReading(), generation: ["axis"] },
    { ...knownReading(), capturedAt: "not-an-instant" }, { ...knownReading(), observedMonotonicMs: -1 },
    { ...knownReading(), nonce: "private" }]) {
    let draws = 0;
    const f = fixture({ timeReader: { frameTimingBudgetMs: 2, read: () => sample, monotonicNow: () => 101 },
      createCanvas: () => ({ width: 0, height: 0, getContext: () => ({ drawImage() { draws++; } }), toBlob() {} }) });
    await f.camera.start(); await assert.rejects(f.camera.capture(new AbortController().signal), failure("capture_failed"));
    assert.equal(draws, 0); f.camera.stop();
  }
});

test("reader configuration is explicit and never starts media on invalid budgets", () => {
  for (const reader of [{ frameTimingBudgetMs: -1, read() {}, monotonicNow() {} },
    { frameTimingBudgetMs: Infinity, read() {}, monotonicNow() {} }, { frameTimingBudgetMs: 1, read() {} }])
    assert.throws(() => fixture({ timeReader: reader }), failure("invalid_input"));
});
