// Exercise the real App and StudentApp route selection with a delayed device confirmation.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { runInNewContext } from "node:vm";
import { URL } from "node:url";
import { setImmediate } from "node:timers/promises";
import { PhotoRetentionController } from "./retention-controller.ts";

const require = createRequire(import.meta.url);
const ts = require("typescript");
const jsx = (type, props) => ({type, props});

function hooks() {
  const slots = [], effects = [];
  let cursor;
  return {
    begin() { cursor = 0; },
    flush() { for (const effect of effects.splice(0)) effect(); },
    close() { for (const slot of slots) slot?.cleanup?.(); },
    useState(value) {
      const i = cursor++;
      if (!(i in slots)) slots[i] = value;
      return [slots[i], next => { slots[i] = next; }];
    },
    useRef(value) { const i = cursor++; return slots[i] ??= {current:value}; },
    useSyncExternalStore(_subscribe, snapshot) { return snapshot(); },
    useEffect(fn, deps) {
      const i = cursor++;
      if (!slots[i] || deps.some((d, n) => slots[i].deps[n] !== d)) {
        effects.push(() => { slots[i]?.cleanup?.(); slots[i] = {deps, cleanup:fn()}; });
      }
    },
  };
}

function component(path, react, modules) {
  const code = ts.transpileModule(readFileSync(new URL(path, import.meta.url), "utf8"), {
    compilerOptions:{module:ts.ModuleKind.CommonJS, jsx:ts.JsxEmit.ReactJSX, target:ts.ScriptTarget.ES2022},
  }).outputText;
  const exports = {};
  const stubs = {react, "react/jsx-runtime":{jsx, jsxs:jsx}, ...modules};
  runInNewContext("(function(require,exports){" + code + "})", {
    window:new globalThis.EventTarget(), document:new globalThis.EventTarget(),
  })(name => stubs[name] ?? {}, exports);
  return exports;
}

function source(initial) {
  let state = initial;
  const listeners = new Set();
  return {getSnapshot:() => state, subscribe(fn) { listeners.add(fn); return () => listeners.delete(fn); },
    set(next) { state = next; for (const fn of listeners) fn(); }, destroy() { listeners.clear(); }};
}

test("student login sweeps on the home route and a later return to study uses the same controller", async () => {
  const now = Date.parse("2026-12-05T00:00:00Z");
  const member = {membershipId:"member", facilityId:"facility", studentId:"student", role:"student"};
  const session = {accountId:"account", authenticatedAt:new Date(now).toISOString(),
    expiresAt:new Date(now + 3600000).toISOString(), memberships:[member]};
  const auth = Object.assign(source({phase:"checking", session:null}), {refresh:async () => {}});
  const study = source({memberships:[member], selectedMembershipId:"member", phase:"connecting", connection:null});
  let path = "/student", scans = 0, controllers = 0;
  const appHooks = hooks(), studentHooks = hooks();
  const HomeView = () => null, StudyView = () => null;
  const {StudentApp} = component("../student-ui/app.tsx", studentHooks, {
    "../ui/router":{usePathname:() => path}, "./home-view":{HomeView}, "./study-view":{StudyView},
  });
  const {App} = component("../App.tsx", appHooks, {
    "./auth/transport":{createAuthTransport:() => ({})},
    "./auth/controller":{AuthController:class { constructor() { return auth; } }},
    "./study/controller":{StudyWorkspaceController:class { constructor() { return study; } }},
    "./student-ui/app":{StudentApp},
    "./capture/retention-controller":{PhotoRetentionController:class extends PhotoRetentionController {
      constructor(options) {
        super({...options,runtime:{now:() => now, digestOwner:async () => "a".repeat(64),
          openPhotos:async () => ({close(){}}), createLocks:() => ({}),
          createStore:() => ({cleanup:async () => { scans++; return []; }})}});
        controllers++;
      }
    }},
  });
  try {
    appHooks.begin(); App(); appHooks.flush();
    auth.set({phase:"signed_in", session});
    appHooks.begin();
    const entry = App().props.children[1].props.children;
    assert.equal(entry.type, StudentApp);
    const renderRoute = () => {
      studentHooks.begin();
      const page = entry.type(entry.props).props.children;
      studentHooks.flush();
      return page;
    };
    assert.equal(renderRoute().type, HomeView);
    assert.equal(scans, 0);
    study.set({...study.getSnapshot(), phase:"connected",
      connection:{facilityId:"facility",studentId:"student",deviceId:"device"}});
    await setImmediate();
    assert.equal(scans, 1, "home completes the login sweep without mounting capture");
    path = "/student/study";
    const studyPage = renderRoute();
    assert.equal(studyPage.type, StudyView);
    assert.equal(studyPage.props.retention, entry.props.retention);
    await setImmediate();
    assert.equal(scans, 1);
    path = "/student"; renderRoute();
    path = "/student/study"; renderRoute();
    await setImmediate();
    assert.equal(scans, 2);
    assert.equal(controllers, 1);
  } finally { studentHooks.close(); appHooks.close(); }
});
