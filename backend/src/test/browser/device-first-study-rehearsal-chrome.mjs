/* global document, navigator, indexedDB, performance, URL, Blob, createImageBitmap, crypto, setInterval, clearInterval */
// Browser globals below are used only in native Chrome callbacks.
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { assertActualAnalysis, assertClosedQuarter, freezeOutbox, assertFrozenRecovery } from "../../../../scripts/service/rehearse-device-first-sync.mjs";
import { readFile, writeFile, rename, access, mkdir, readdir } from "node:fs/promises";
import { resolve, basename } from "node:path";
import { pathToFileURL } from "node:url";
import { createHash } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";

const [frontend, springPort, output] = process.argv.slice(2);
const fixture = JSON.parse(await readFile(resolve(output, "fixture.json"), "utf8"));
const full = fixture.mode === "full", origin = "http://127.0.0.1:39722";
assert.ok(!full,"full_native_boundary_cases_under_review_run_smoke_only");
const contract=createRequire(pathToFileURL(resolve(frontend,"package.json")))("@runners-high/contracts");
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
assert.ok(password && process.env.RHV_PLAYWRIGHT_MODULE && process.env.RHV_CHROME_PATH);
delete process.env.RHV_BROWSER_FIXTURE_PASSWORD;
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
const sha = bytes => createHash("sha256").update(bytes).digest("hex");
const write = async (name, value) => { const path = resolve(output, name); await writeFile(path + ".tmp", JSON.stringify(value, null, 2)); await rename(path + ".tmp", path); };
const exists = async name => { try { await access(resolve(output, name)); return true; } catch { return false; } };
async function control(name, timeout = 120000) {
  const until = performance.now() + timeout;
  while (!await exists(name)) { if(await exists("manual-abort.json"))throw new Error("manual_native_gate_interrupted_by_parent");assert.ok(performance.now() < until, `control_timeout:${name}`); await delay(100); }
  return JSON.parse(await readFile(resolve(output, name), "utf8"));
}
const checks = [], requests = [], responses = [], errors = [], apiStatuses=[];
const heldBatchIds=new Set(),heldPlanIds=new Set();
const result = { status: "running", mode: fixture.mode, app: "frontend/src/App.tsx", checks, limitations: ["Synthetic PNG-backed camera only; actual default camera JPEG/A/WASM; no accuracy/physical camera claim", "1h explicit isolated lab TTL, native elapsed time; no operating defaults changed", "No product runtime DI, fake picker, fake storage persist, synthetic A output or fake report/job/context"] };
let studentContext, teacherBrowser, teacherContext, student, teacher, server, dropSummary = full, offline = false,quarterWitness=null,captureProfile,frozenCore=null,mainPlanId=null;
const profile = resolve(output, "chrome-profile");
const redact = value => String(value).replaceAll(password, "[password-redacted]");
const snapshot = page => page.evaluate(async () => {
  const names = (await indexedDB.databases()).map(db => db.name).filter(name => /^rhv-(study-details|photos|interval-evidence|capture-plans|interval-plans|interval-control|delivery)/.test(name));
  const found = {};
  for (const name of names) {
    const db = await new Promise((done, reject) => { const q = indexedDB.open(name); q.onsuccess = () => done(q.result); q.onerror = () => reject(q.error); });
    try {
      const stores = [...db.objectStoreNames]; if (!stores.length) continue;
      const tx = db.transaction(stores, "readonly"), data = {};
      const complete = new Promise((done, reject) => { tx.oncomplete = done; tx.onabort = () => reject(tx.error); });
      await Promise.all(stores.map(store => new Promise((done, reject) => { const q = tx.objectStore(store).getAll(); q.onsuccess = () => { data[store] = q.result; done(); }; q.onerror = () => reject(q.error); })));
      await complete;
      found[name] = JSON.parse(JSON.stringify(data, (_key, value) => value?.kind === "directory" && typeof value.getFileHandle === "function" ? { kind: value.kind, name: value.name, nativeHandle: true } : value));
    } finally { db.close(); }
  }
  return found;
});
const detailRows = state => Object.entries(state).filter(([name]) => name.startsWith("rhv-study-details-v1-")).flatMap(([, value]) => value.details ?? []);
const outboxRows = state => Object.entries(state).filter(([name]) => name.startsWith("rhv-study-details-v1-")).flatMap(([, value]) => value.documents ?? []).filter(row => row.namespace === "interval-outbox");
const planDetails=(state,plan)=>detailRows(state).filter(row=>row.run.slotIdPrefix===plan);
const planOutbox=(state,plan)=>outboxRows(state).filter(row=>row.value.submission.batch.scope.planId===plan);
async function waitState(page, predicate, timeout = 60000) {
  const until = performance.now() + timeout;let lastState=null;
  while (performance.now() < until) { const state = await snapshot(page);lastState=state;if (predicate(state)) return state; await delay(100); }
  await write("native-idb-condition-timeout.json",lastState);
  throw new Error("native_idb_condition_timeout");
}
async function launchStudent(serverNow, initialOffset, freshLogin=false) {
  const wallOffset = initialOffset ?? serverNow - Date.now();
  studentContext = await chromium.launchPersistentContext(profile, { executablePath: process.env.RHV_CHROME_PATH, headless: false, viewport: { width: 1440, height: 1100 }, args: ["--disable-background-networking", "--disable-component-update", "--no-proxy-server"] });
  result.browser={actualVersion:studentContext.browser().version(),executablePath:process.env.RHV_CHROME_PATH,headless:false,profile,args:["--disable-background-networking","--disable-component-update","--no-proxy-server"],defaultPlaywrightFlags:"Recorded by DEBUG=pw:browser; no OS picker/permission flags"};
  studentContext.on("close", () => console.info("WI07 student context closed"));
  await studentContext.addInitScript(({ wallOffset, images }) => {
    // One initial offset before calibration; Date constructors and Date.now agree. Native timers run normally.
    const NativeDate = Date;
    globalThis.Date = new Proxy(NativeDate, { construct(target, args) { return Reflect.construct(target, args.length ? args : [target.now() + wallOffset]); }, apply(target) { return new target(target.now() + wallOffset).toString(); }, get(target, key) { return key === "now" ? () => target.now() + wallOffset : Reflect.get(target, key); } });
    const camera = { calls: 0, sources: [], startedAt: null };
    globalThis.__wi07SyntheticCamera = camera;
    Object.defineProperty(navigator.mediaDevices, "getUserMedia", { configurable: true, value: async () => {
      camera.calls++;
      const bitmaps = [];
      for (const item of images) {
        const bytes = await (await fetch(item.url)).arrayBuffer();
        const hash = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), n => n.toString(16).padStart(2, "0")).join("");
        if (hash !== item.sha256) throw Error("synthetic_camera_input_hash_mismatch");
        bitmaps.push(await createImageBitmap(new Blob([bytes], { type: "image/png" })));
      }
      const canvas = document.createElement("canvas"); canvas.width = bitmaps[0].width; canvas.height = bitmaps[0].height;
      const paint = canvas.getContext("2d"), stream = canvas.captureStream(15), track = stream.getVideoTracks()[0];
      const draw = () => {
        const elapsed = camera.startedAt === null ? 0 : performance.now() - camera.startedAt;
        // Explicit test inputs; each actual JPEG label remains whatever the real A returns.
        const sequence = [0, 2, 1, 2, 3, 2, 3, 4, 0, 3];
        const index = sequence[Math.min(sequence.length - 1, Math.floor(elapsed / 100000))];
        paint.drawImage(bitmaps[index], 0, 0);
        if (camera.sources.at(-1)?.index !== index) camera.sources.push({ index, url: images[index].url, pngHash: images[index].sha256, elapsed });
      };
      draw();const timer = setInterval(() => { if (track.readyState === "ended") { clearInterval(timer); for (const b of bitmaps) b.close(); } else draw(); }, 60);
      return stream;
    } });
  }, { wallOffset, images: fixture.images });
  await studentContext.route("**/api/study-intervals/sync", async route => {
    const body = route.request().postData(), parsed = JSON.parse(body); requests.push({ path: "/api/study-intervals/sync", body, sha256: sha(body), batchId: parsed.batch.batchId, revision: parsed.batch.revision });
    if(offline||parsed.batch.scope.studentId==="other"||heldBatchIds.has(parsed.batch.batchId)||heldPlanIds.has(parsed.batch.scope.planId)){await route.abort("internetdisconnected");return;}
    const response = await route.fetch(); const text = await response.text(); responses.push({ batchId: parsed.batch.batchId, status: response.status(), body: JSON.parse(text) });
    if (dropSummary && response.ok()) { dropSummary = false; checks.push("actual_committed_summary_reply_dropped"); await write("lost-summary-reply.json", { request: parsed, response: JSON.parse(text), status: response.status() }); await route.abort("failed"); }
    else await route.fulfill({ response, body: text });
    await response.dispose();
  });
  student = studentContext.pages()[0] ?? await studentContext.newPage(); student.setDefaultTimeout(90000);
  student.on("pageerror", error => errors.push(redact(error.message)));
  student.on("close", () => console.info("WI07 student page closed")); student.on("crash", () => console.info("WI07 student page crashed"));
  student.on("response", async response => { const path = new URL(response.url()).pathname; if(path.startsWith("/api/"))apiStatuses.push({path,status:response.status(),at:Date.now()}); if (path === "/api/observations/capture-plan-events") { try { const body = await response.json(),event=response.request().postDataJSON(); responses.push({ path, kind:event.kind,planId:event.planId,status: response.status(), body }); } catch { /* cancelled request is separate */ } } });
  if(freshLogin)await studentContext.clearCookies({name:"SESSION"});
  await student.goto(origin); await student.bringToFront(); console.info("WI07 App loaded");
}
async function login(page, account) {
  await page.getByLabel("아이디", { exact: true }).fill(account + ".login"); await page.getByLabel("비밀번호", { exact: true }).fill(password);
  const response = page.waitForResponse(r => new URL(r.url()).pathname === "/api/auth/login" && r.request().method() === "POST");
  await page.getByRole("button", { name: "로그인", exact: true }).click(); assert.equal((await response).status(), 204); console.info("WI07 actual login204",account); 
  const session = await page.evaluate(async () => { const response = await fetch("/api/auth/session"); return { status: response.status, body: await response.json() }; });
  await write("auth-session-" + account + "-" + Date.now() + ".json", { ...session, url: page.url(), headings: await page.getByRole("heading").allTextContents() });
  assert.equal(session.status,200,"genuine session must survive the explicitly aligned lab clock");
  await page.getByRole("heading", { name: "반갑습니다.", exact: true }).waitFor();
}
async function compareFiles(state,plan=null) {
  const files = [];
  for (const row of detailRows(state).filter(row=>plan===null||row.run.slotIdPrefix===plan)) {
    assert.deepEqual(row.expectedModel, fixture.model);
    if(row.analysis?.submission.inferenceStatus==="success")assertActualAnalysis(row,fixture.model,contract);
    else if(row.analysis)assert.ok(contract.validateObservationEnvelope(row.analysis).ok,"failed analysis remains distinct and valid");
    if (row.local.status !== "stored") continue;
    const tables = Object.values(state).flatMap(t => t.photos ?? []), index = tables.find(p => p.ref.captureId === row.capture.captureId);
    assert.ok(index, "native_photo_index_ref_missing"); assert.equal(basename(index.fileName), index.fileName);
    const bytes = await readFile(resolve(fixture.approvedFolder, index.fileName));
    assert.equal(bytes.length, row.local.ref.byteSize); assert.equal(sha(bytes), row.local.ref.contentHash); assert.equal(index.ref.contentHash, row.capture.imageRef.contentHash);
    files.push({ filename: index.fileName, captureId: row.capture.captureId, hash: sha(bytes), bytes: bytes.length, ref: row.local.ref });
  }
  assert.ok(files.length); return files;
}
async function verifiedCaptureStart(page,capture){
  const received=page.waitForResponse(r=>new URL(r.url()).pathname==="/api/observations/capture-plan-events"&&r.request().method()==="POST"&&r.request().postDataJSON().kind==="start");
  await capture.getByRole("button",{name:"사진 촬영 시작",exact:true}).click();const response=await received;assert.equal(response.status(),201);const body=await response.json();assert.equal(body.receipt.verification,"verified");return response.request().postDataJSON().planId;
}
async function teacherAt(phase, revision) {
  if (!teacherBrowser) { teacherBrowser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true }); teacherContext = await teacherBrowser.newContext(); }
  await teacherContext.clearCookies(); teacher = await teacherContext.newPage(); teacher.setDefaultTimeout(45000);
  const offset = phase.serverNow - Date.now(); await teacher.addInitScript(offset => { const native = Date.now.bind(Date); Date.now = () => native() + offset; }, offset);
  await teacher.goto(origin); await login(teacher, "teacher");
  const daily = teacher.getByRole("region", { name: "교사 일일 보고", exact: true }); await daily.getByLabel("운영일", { exact: true }).fill(fixture.day); await daily.getByRole("button", { name: "보고 조회", exact: true }).click();
  await daily.getByRole("button", { name: new RegExp(`^Student · 발행본 ${revision} · 15분 구간 자료`) }).click();
  return daily.getByRole("region", { name: "학생 보고", exact: true });
}
try {
  process.env.VITE_STUDENT_INTERVAL_SYNC = "true"; process.env.VITE_STUDY_MODEL_MANIFEST_URL = fixture.manifestUrl;
  server = await createServer({ root: frontend, configFile: resolve(frontend, "vite.config.ts"), publicDir: fixture.publicRoot, cacheDir: resolve(output, "vite-cache"), server: { host: "127.0.0.1", port: 39722, strictPort: true, hmr: false, proxy: { "/api": { target: `http://127.0.0.1:${springPort}`, changeOrigin: false } } } });
  await server.listen(); await launchStudent(fixture.serverNow, fixture.wallOffsetMs); await login(student, "student");
  const study = student.getByRole("region", { name: "내 학습 시간", exact: true }), capture = student.getByRole("region", { name: "내 학습 사진", exact: true });
  const studyStart=student.waitForResponse(r=>new URL(r.url()).pathname==="/api/study/session/commands"&&r.request().method()==="POST");
  await study.getByRole("button", { name: "학습 시작", exact: true }).click();assert.equal((await studyStart).status(),200);
  await study.getByText("학습 중",{exact:true}).waitFor();
  await write("before-capture-prepare.json",{ui:await capture.innerText(),study:await study.innerText()});
  const clockReady=student.waitForResponse(r=>new URL(r.url()).pathname==="/api/observations/clock/commit"&&r.request().method()==="POST");
  await capture.getByRole("button", { name: "촬영 준비", exact: true }).click();const committedClock=await clockReady;assert.equal(committedClock.status(),200);captureProfile=(await committedClock.json()).measurement;
  await capture.locator(".capture-checks > span").nth(3).getByText("준비됨", { exact: true }).waitFor();
  await write("pre-picker.json", { ui: await capture.innerText(), model: fixture.model, researchOnly: true, crossOriginIsolated: await student.evaluate(() => globalThis.crossOriginIsolated) });
  for (let attempt = 1; attempt <= 2; attempt++) {
    // Establish a CUA handle while AX is still responsive, before opening the OS modal.
    await student.bringToFront();await student.evaluate(()=>{document.title="WI07 · 39722 · 개발 리허설";});
    const session=await studentContext.newCDPSession(student),window=await session.send("Browser.getWindowForTarget");await session.detach();
    const goFile="native-picker-go-"+attempt+".json";
    await write("native-window-ready.json",{schemaVersion:1,attempt,origin,title:await student.title(),profile,executablePath:process.env.RHV_CHROME_PATH,window,approvedFolder:fixture.approvedFolder,goFile,action:"Root CUA must first identify this exact App window/39722, then write matching origin+attempt to goFile; no modal is open yet",abortFile:"manual-abort.json"});
    const go=await control(goFile,Number.POSITIVE_INFINITY);assert.equal(go.origin,origin);assert.equal(go.attempt,attempt);
    await write("native-picker-ready.json", { schemaVersion: 1, attempt, origin, profile, approvedFolder: fixture.approvedFolder, action: attempt === 1 ? "Root CUA: cancel first picker to exercise native cancellation, then select exact folder on second attempt" : "Root CUA: select/allow only approved exact folder", waitsFor: "Actual App folder-ready; no picker/permission/storage override" });
    await student.bringToFront(); await capture.getByRole("button", { name: "저장 폴더 선택", exact: true }).click();
    let waiting=true;
    const abort=async()=>{while(waiting){if(await exists("manual-abort.json"))throw new Error("manual_native_gate_interrupted_by_parent");await delay(100);}};
    try{await Promise.race([student.waitForFunction(() => { const value = document.querySelector(".capture-checks > span strong")?.textContent; return value === "준비됨" || value === "선택 필요" && [...document.querySelectorAll("button")].some(b => b.textContent === "저장 폴더 선택" && !b.disabled); }, null, { timeout: 0 }),abort()]);}finally{waiting=false;}
    if (await capture.locator(".capture-checks > span").first().getByText("준비됨", { exact: true }).count()) { checks.push("native_os_folder_selected"); break; }
    checks.push("native_folder_cancelled_without_capture"); await write("native-picker-cancelled.json", { attempt, ui: await capture.innerText() });
  }
  assert.ok(checks.includes("native_os_folder_selected"));
  await capture.getByRole("button", { name: "카메라 준비", exact: true }).click();
  if (full) {
    const nextQuarter = Math.ceil((await student.evaluate(() => Date.now())) / 900000) * 900000;
    const startAt = nextQuarter - 15000, until = performance.now() + 900000;
    while (await student.evaluate(() => Date.now()) < startAt) { assert.ok(performance.now() < until); await delay(200); }
    const current = await student.evaluate(() => Date.now()); assert.ok(current + 1050000 < fixture.serverNow + fixture.labTtlMs / 2, "setup_too_slow_for_safe_half_lease_horizon");
  }
  await student.evaluate(() => { globalThis.__wi07SyntheticCamera.startedAt = performance.now(); });
  const elapsedStart = performance.now();mainPlanId=await verifiedCaptureStart(student,capture);
  let state = await waitState(student, s => planDetails(s,mainPlanId).some(row => row.analysis?.submission.inferenceStatus === "success"), 120000);
  await student.waitForFunction(() => globalThis.__wi07SyntheticCamera.calls > 0);
  const successful=planDetails(state,mainPlanId).find(row=>row.analysis?.submission.inferenceStatus==="success");assertActualAnalysis(successful,fixture.model,contract);
  const firstFiles = await compareFiles(state,mainPlanId); await write("first-native-jpeg.json", { files: firstFiles, details: detailRows(state), ui: await capture.innerText() });
  await student.screenshot({ path: resolve(output, "first-native-jpeg.png"), fullPage: true });
  checks.push("actual_default_app_jpeg_a_native_idb_os_hash_match");
  assert.equal((await control("native-picker-observed.json",Number.POSITIVE_INFINITY)).observed,true);
  if (full) {
    while (performance.now() - elapsedStart < 1000000) { await delay(1000); state = await snapshot(student); assert.ok(!offline); }
    const fullQuarter=outboxRows(state).find(row=>Date.parse(row.value.submission.batch.window.end)-Date.parse(row.value.submission.batch.window.start)===900000);
    assert.ok(fullQuarter,"complete_real_quarter_not_frozen");
    quarterWitness=assertClosedQuarter(fullQuarter,planDetails(state,mainPlanId),fixture.model,contract);
    await write("closed-quarter-witness.json",quarterWitness);
    assert.ok(responses.some(row => row.path?.includes("capture-plan-events") && row.body.receipt?.verification === "verified"), "verified_START_required_before_native_offline");
    offline = true;await studentContext.setOffline(true); // The real offline event automatically stops the default producer.
  } else await capture.getByRole("button", { name: "촬영 중지", exact: true }).click();
  state = await waitState(student, s => Object.values(s).some(t => t.plans?.some(p => p.stop)) && outboxRows(s).length > 0 && detailRows(s).every(row => row.analysis !== null || row.unavailableReason !== null), 90000);
  if(!full)state=await waitState(student,s=>outboxRows(s).length>0&&outboxRows(s).every(row=>row.value.state==="acknowledged"&&row.value.batchReceipt),90000);
  const files = await compareFiles(state,mainPlanId), details = planDetails(state,mainPlanId);
  if(full){frozenCore=freezeOutbox(planOutbox(state,mainPlanId),contract);assert.ok(frozenCore.some(row=>row.originalReceipt===null),"offline_STOP_partial_must_still_be_never_ACKed");}
  await write("native-after-stop.json", state);
  await write("capture-stopped.json", { elapsedMs: performance.now() - elapsedStart, offline, quarterWitness, frozenCore, captureProfile, detailCount: details.length, files, lastLocalExpiry: Math.max(...details.map(r => r.expiresAt), ...files.map(r => Date.parse(r.ref.localExpiresAt))), outbox: outboxRows(state), inputCamera: await student.evaluate(() => globalThis.__wi07SyntheticCamera) });
  if (!full) {
    assert.ok(outboxRows(state).every(row => row.value.submission.batch.candidates.length === 0), "unverified_model_must_not_select_photos");
    checks.push("actual_unverified_short_STOP_partial_without_raw_upload_or_auto_photo");
  } else {
    await studentContext.close(); studentContext = null;
    const first = await control("first-published.json"); const detail = await teacherAt(first, 1);
    await detail.getByRole("button", { name: "이 발행본 확인", exact: true }).click(); await detail.getByText(/내 확인 완료/).waitFor(); await write("first-confirmed.json", { text: await detail.innerText() });
    const reconnect = await control("reconnect.json");assert.ok(reconnect.serverNow>Date.parse(captureProfile.validUntil));offline=false;
    await launchStudent(reconnect.serverNow,undefined,true);await login(student,"student");
    state = await waitState(student, s => frozenCore.length>0&&frozenCore.every(old=>outboxRows(s).some(row=>row.id===old.batchId&&row.value.state==="acknowledged"&&row.value.batchReceipt)),150000);
    const lost=await control("lost-summary-reply.json");assertFrozenRecovery(frozenCore,outboxRows(state),{firstCutoff:fixture.firstCutoff,secondCutoff:fixture.secondCutoff,profileValidUntil:captureProfile.validUntil,lost,requests},contract);
    assert.equal(await student.evaluate(() => globalThis.__wi07SyntheticCamera.calls), 0, "recovery_must_not_need_new_camera_or_START");
    await write("recovered.json", { outbox: outboxRows(state), state, responses, requests });
    const second = await control("second-published.json"); const revision = second.report.target.revision;assert.equal(revision,2,"changed02_requires_actual_student_revision2");
    assert.notDeepEqual(second.report.sourceManifest,first.report.sourceManifest);
    for(const row of frozenCore.filter(row=>row.originalReceipt===null))assert.ok(second.report.sourceManifest.selected.some(source=>source.batchId===row.batchId&&source.contentHash===row.contentHash&&source.revision===row.revision),"changed02_must_include_that_newly_received_partial");
    const secondDetail = await teacherAt(second, revision);
    const image = secondDetail.getByRole("img", { name: "선정된 관찰 근거 사진", exact: true }); await image.first().waitFor();
    for (let i = 0; i < await image.count(); i++) await image.nth(i).evaluate(img => img.decode());
    await write("second-checked.json", { revision, text: await secondDetail.innerText(), images: await image.count() });
    const expiry = await control("expiry.json"); await studentContext.close(); studentContext = null; await launchStudent(expiry.serverNow,undefined,true);await login(student,"student");
    state = await waitState(student, s => detailRows(s).length === 0, 90000);
    for (const file of files) { assert.equal(await access(resolve(fixture.approvedFolder, file.filename)).then(() => true, () => false), false, "expired_owned_OS_file_not_cleaned"); }
    await write("expiry-checked.json", { details: detailRows(state), expiredFiles: files.map(f => f.filename), state });
    checks.push("full_real_quarter_offline_first_late_fresh_login_profile_scheduler_reports_confirm_photo_and_native_cleanup");
  }
  result.status = "pass";
} catch (error) {
  result.status = await exists("manual-abort.json") ? "interrupted" : "failed"; result.error = redact(error.stack); process.exitCode = 1;
  if (student && !student.isClosed()) { await student.screenshot({ path: resolve(output, "failure.png"), fullPage: true }).catch(() => {}); await writeFile(resolve(output, "failure.html"), await student.content()).catch(() => {}); }
} finally {
  result.apiStatuses=apiStatuses;result.errors = errors; result.requests = requests; result.responses = responses;
  await write("browser-result.json", result);
  await studentContext?.close(); await teacherContext?.close(); await teacherBrowser?.close(); await server?.close();
  // Keep the own persistent profile and actual created files as inspectable proof. Product cleanup runs in full expiry phase.
  await mkdir(resolve(output, "cleanup"), { recursive: true }); await write("cleanup/result.json", { ownedContextsClosed: true, viteClosed: true, externalFilesDeletedByHarness: false, approvedFolder: fixture.approvedFolder, currentFiles: await readdir(fixture.approvedFolder), profileRelative: basename(profile) });
}
