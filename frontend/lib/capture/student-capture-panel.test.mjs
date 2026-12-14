// Hook/adapter lifecycle regression harness; native DOM/camera validation is a separate check.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { runInNewContext } from "node:vm";
import { URL } from "node:url";
import { setImmediate } from "node:timers/promises";

const { AbortController, EventTarget, crypto } = globalThis;
const require = createRequire(import.meta.url);
const ts = require("typescript");
const source = new URL("../../app/study/student-capture-panel.tsx", import.meta.url);
const deferred = () => {
  let resolve;
  const promise = new Promise(ok => { resolve = ok; });
  return { resolve, promise };
};

function harness() {
  const slots = [], pending = [], cameras = [], producers = [], stores = [];
  let cursor = 0;
  const react = {
    useRef(initial) { const at = cursor++; return slots[at] ??= { current: initial }; },
    useState(initial) {
      const at = cursor++; if (!(at in slots)) slots[at] = initial;
      return [slots[at], value => { slots[at] = typeof value === "function" ? value(slots[at]) : value; }];
    },
    useSyncExternalStore(_subscribe, snapshot) { return snapshot(); },
    useEffect(callback, deps) {
      const at = cursor++, previous = slots[at];
      if (!previous || deps.some((value, i) => !Object.is(value, previous.deps[i])))
        pending.push(() => { previous?.cleanup?.(); slots[at] = { deps, cleanup: callback() }; });
    },
  };
  const dom = new EventTarget(); dom.visibilityState = "visible";
  const wnd = new EventTarget();
  const sameOwner = (a, b) => Boolean(a && b && ["facilityId", "studentId", "deviceId"].every(key => a[key] === b[key]));
  class Producer {
    listeners = new Set();
    state = { phase: "idle", streamId: null, issue: null, inFlight: false };
    constructor(ports) { this.ports = ports; producers.push(this); }
    subscribe(fn) { this.listeners.add(fn); return () => this.listeners.delete(fn); }
    getSnapshot() { return this.state; }
    stop(reason) {
      if (this.state.phase !== "running") return;
      this.state = { ...this.state, phase: "stopped", issue: reason ?? null };
      this.ports.camera.stop(); for (const listener of this.listeners) listener();
    }
    run() { this.state = { ...this.state, phase: "running" }; for (const listener of this.listeners) listener(); }
  }
  const stubs = {
    react,
    "react/jsx-runtime": { jsx: (type, props) => ({ type, props }), jsxs: (type, props) => ({ type, props }) },
    "../../lib/capture/browser-camera": { createBrowserCamera() {
      const listeners = new Set();
      const camera = {
        state: { status: "idle", failure: null }, stops: 0, startGate: null,
        subscribe(fn) { listeners.add(fn); return () => listeners.delete(fn); },
        getState() { return this.state; },
        emit(status, failure = null) { this.state = { status, failure }; for (const listener of listeners) listener(); },
        async start() { this.emit("starting"); if (this.startGate) await this.startGate;
          this.emit("ready"); },
        stop() { this.stops++; this.emit("idle"); },
      };
      cameras.push(camera); return camera;
    } },
    "../../lib/capture/browser-locks": { createBrowserCaptureLocks: () => ({}) },
    "../../lib/capture/photo-store": { createLocalPhotoStore: ports => { stores.push(ports); return {}; } },
    "../../lib/capture/scheduler": { browserCaptureTimer: {}, StudyCaptureProducer: Producer },
    "../../lib/capture/maintenance": { createPhotoMaintenance: () => ({ run() {}, stop() {} }), onPhotoPageReturn: () => () => {} },
    "../../lib/capture/policy": { sameOwner, sameBinding: sameOwner },
    "./capture.module.css": {},
  };
  const output = ts.transpileModule(readFileSync(source, "utf8"), { compilerOptions: {
    module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022, jsx: ts.JsxEmit.ReactJSX, esModuleInterop: true,
  } }).outputText;
  const module = { exports: {} };
  runInNewContext(`(function(require,module,exports){${output}\n})`, { AbortController, Date, document: dom, window: wnd, crypto })(
    name => { if (!(name in stubs)) throw new Error(`Unexpected dependency: ${name}`); return stubs[name]; }, module, module.exports);
  const query = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a" };
  const props = {
    controller: { subscribe: () => () => {}, getSnapshot: () => ({ query, phase: "ready", captureAllowedBySession: true }),
      captureBinding: () => ({ ...query, sessionId: "session-a", sessionRevision: 1 }) },
    index: {}, policy: { mimeType: "image/jpeg", version: "capture-v1" }, storagePolicy: { retentionDays: 7 },
    cameraConfig: { width: 640, height: 480, jpegQuality: 0.8 },
    onFolderSelected() {}, onCapture: async () => {}, onEvent() {}, authorizeEvidenceRequest: async () => true,
  };
  const nodes = function* (node) {
    if (node && typeof node === "object") { yield node;
      for (const child of [node.props?.children].flat(Infinity)) yield* nodes(child); }
  };
  const render = (next = props) => {
    cursor = 0; const tree = module.exports.StudentCapturePanel(next);
    for (const node of nodes(tree)) if (node.type === "video") node.props.ref.current ??= {};
    return tree;
  };
  const effects = () => { for (const action of pending.splice(0)) action(); };
  const button = (tree, label) => [...nodes(tree)].find(node => node.type === "button" && node.props.children === label);
  const text = node => typeof node === "string" ? node : Array.isArray(node) ? node.map(text).join(" ")
    : node && typeof node === "object" ? text(node.props?.children) : "";
  const unmount = () => { for (const slot of slots) slot?.cleanup?.(); };
  return { render, effects, button, text, unmount, cameras, producers, stores, props };
}

test("semantic policy replacement resets stopped camera readiness and preparation controls", async () => {
  const h = harness(); h.render(); h.effects();
  h.button(h.render(), "카메라 준비").props.onClick(); await setImmediate();
  assert.equal(h.button(h.render(), "카메라 준비").props.disabled, true);
  const next = { ...h.props, policy: { ...h.props.policy, version: "capture-v2" } };
  h.render(next); h.effects(); const tree = h.render(next);
  assert.equal(h.cameras.length, 2); assert.equal(h.cameras[0].state.status, "idle");
  assert.equal(h.cameras[1].state.status, "idle");
  assert.equal(h.button(tree, "카메라 준비").props.disabled, false); h.unmount();
});

test("equal config objects and new callbacks retain the running runtime and use latest committed handlers", async () => {
  const h = harness(); h.render(); h.effects();
  h.button(h.render(), "카메라 준비").props.onClick(); await setImmediate(); h.producers[0].run();
  let captures = 0, events = 0, authorization = 0;
  const next = { ...h.props, policy: { ...h.props.policy }, storagePolicy: { ...h.props.storagePolicy },
    cameraConfig: { ...h.props.cameraConfig }, onCapture: async () => { captures++; }, onEvent: () => { events++; },
    authorizeEvidenceRequest: async () => { authorization++; return false; } };
  h.render(next); h.effects(); const tree = h.render(next);
  assert.equal(h.cameras.length, 1); assert.equal(h.producers.length, 1); assert.equal(h.cameras[0].stops, 0);
  assert.equal(h.cameras[0].state.status, "ready"); assert.equal(h.producers[0].state.phase, "running");
  assert.equal(h.button(tree, "카메라 준비").props.disabled, true);
  await h.producers[0].ports.consume({ local: { status: "stored" } }, new AbortController().signal);
  h.producers[0].ports.onEvent({ kind: "test-event" });
  assert.equal(await h.stores[0].authorizeRequest({}), false);
  assert.equal(captures, 1); assert.equal(events, 1); assert.equal(authorization, 1); h.unmount();
});

test("camera interruption immediately clears readiness, stops running capture and displays the cause", async () => {
  const h = harness(); h.render(); h.effects();
  h.button(h.render(), "카메라 준비").props.onClick(); await setImmediate(); h.producers[0].run();
  h.cameras[0].emit("interrupted", "interrupted");
  const tree = h.render();
  assert.equal(h.producers[0].state.phase, "stopped");
  assert.equal(h.producers[0].state.issue, "camera_interrupted");
  assert.equal(h.button(tree, "카메라 준비").props.disabled, false);
  assert.match(h.text(tree), /카메라 연결이 중단됐습니다/); h.unmount();
});

test("late preparation from replaced runtime cannot make the new idle camera ready", async () => {
  const h = harness(); h.render(); h.effects(); const gate = deferred(); h.cameras[0].startGate = gate.promise;
  h.button(h.render(), "카메라 준비").props.onClick();
  const next = { ...h.props, cameraConfig: { ...h.props.cameraConfig, width: 1280 } };
  h.render(next); h.effects(); gate.resolve(); await setImmediate();
  const tree = h.render(next);
  assert.equal(h.cameras.length, 2); assert.equal(h.cameras[1].state.status, "idle");
  assert.equal(h.button(tree, "카메라 준비").props.disabled, false); h.unmount();
});
