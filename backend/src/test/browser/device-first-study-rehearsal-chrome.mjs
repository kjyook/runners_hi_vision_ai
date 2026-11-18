/* global document, navigator, indexedDB, performance, URL, Blob, createImageBitmap, crypto, setInterval, clearInterval */
// Browser globals below are used only in native Chrome callbacks.
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { materializeIntervalOutbox, hasCompleteIntervalAck, assertActualAnalysis, assertClosedQuarter, freezeOutbox, assertFrozenRecovery } from "../../../../scripts/service/rehearse-device-first-sync.mjs";
import { readFile, writeFile, rename, access, mkdir, readdir, unlink } from "node:fs/promises";
import { resolve, basename } from "node:path";
import { pathToFileURL } from "node:url";
import { createHash } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";

const [frontend, springPort, output] = process.argv.slice(2);
const fixture = JSON.parse(await readFile(resolve(output, "fixture.json"), "utf8"));
const full = fixture.mode === "full", continuation=fixture.mode==="continuation", scoped = ["offline-resume","photo-tail"].includes(fixture.mode), photoTail=fixture.mode==="photo-tail", origin = "http://127.0.0.1:39722";
// Full entry remains disabled until the complete boundary draft is frozen/reviewed.
assert.ok(!(full||scoped||continuation)||process.env.RHV_WI07_REVIEWED_FULL==="1","reviewed_native_boundary_source_required");
const contract=createRequire(pathToFileURL(resolve(frontend,"package.json")))("@runners-high/contracts");
const password = process.env.RHV_BROWSER_FIXTURE_PASSWORD;
assert.ok(password && process.env.RHV_PLAYWRIGHT_MODULE && process.env.RHV_CHROME_PATH);
delete process.env.RHV_BROWSER_FIXTURE_PASSWORD;
const { chromium } = await import(pathToFileURL(process.env.RHV_PLAYWRIGHT_MODULE));
const { createServer } = await import(pathToFileURL(resolve(frontend, "node_modules/vite/dist/node/index.js")));
const sha = bytes => createHash("sha256").update(bytes).digest("hex");
let writeSequence=0,permissionRound=0;
const write = async (name,value) => {const path=resolve(output,name),temporary=path+"."+process.pid+"."+(++writeSequence)+".tmp";await writeFile(temporary,JSON.stringify(value,null,2));await rename(temporary,path);};
const exists = async name => { try { await access(resolve(output, name)); return true; } catch { return false; } };
async function control(name, timeout = 120000) {
  const manual=!Number.isFinite(timeout),until=performance.now()+timeout;
  if(manual)await write("manual-waiting.json",{control:name,origin});
  try{while(!await exists(name)){if(await exists("manual-abort.json"))throw Error("manual_native_gate_interrupted_by_parent");assert.ok(performance.now()<until,`control_timeout:${name}`);await delay(100);}return JSON.parse(await readFile(resolve(output,name),"utf8"));}
  finally{if(manual)await unlink(resolve(output,"manual-waiting.json")).catch(error=>{if(error.code!=="ENOENT")throw error;});}
}
const checks = [], requests = [], responses = [], errors = [], apiStatuses=[],teacherDiagnostics=[];
const teacherDiagnostic=value=>{teacherDiagnostics.push(value);if(teacherDiagnostics.length>256)teacherDiagnostics.shift();};
const heldBatchIds=new Set(),heldPlanIds=new Set();
const result = { status: "running", mode: fixture.mode, app: "frontend/src/App.tsx", checks, limitations: ["Synthetic PNG-backed camera only; actual default camera JPEG/A/WASM; no accuracy/physical camera claim", "1h explicit isolated lab TTL, native elapsed time; no operating defaults changed", "No product runtime DI, fake picker, fake storage persist, synthetic A output or fake report/job/context"] };
let studentContext, teacherBrowser, teacherContext, student, teacher, server, dropSummary = full||continuation, offline = false,quarterWitness,captureProfile,frozenCore=null,mainPlanId,foreignWitness=null,foreignAckWitness=null,foreignAckPlanId=null,foreignAckOwner=null,expiryFrozen=null,currentStudyCommand=null,currentAccount=null;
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
const outboxRows = state => materializeIntervalOutbox(state, contract);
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
  await studentContext.addInitScript(({ wallOffset, images, photoTail }) => {
    // One initial offset before calibration; Date constructors and Date.now agree. Native timers run normally.
    const NativeDate = Date;
    globalThis.Date = new Proxy(NativeDate, { construct(target, args) { return Reflect.construct(target, args.length ? args : [target.now() + wallOffset]); }, apply(target) { return new target(target.now() + wallOffset).toString(); }, get(target, key) { return key === "now" ? () => target.now() + wallOffset : Reflect.get(target, key); } });
    const camera = { calls: 0, sources: [], startedAt: null,events:[],timeSamples:[] };
    const event=(kind,extra={})=>{camera.events.push({kind,wall:Date.now(),mono:performance.now(),visibility:document.visibilityState,focus:document.hasFocus(),...extra});if(camera.events.length>4096)camera.events.shift();};
    document.addEventListener("visibilitychange",()=>event("visibilitychange"));globalThis.addEventListener("focus",()=>event("focus"));globalThis.addEventListener("blur",()=>event("blur"));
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
      for(const kind of ["ended","mute","unmute"])track.addEventListener(kind,()=>event("track_"+kind,{readyState:track.readyState,muted:track.muted,enabled:track.enabled}));
      const stop=track.stop.bind(track);track.stop=()=>{event("track_stop_called",{readyState:track.readyState});return stop();};
      let previous={wall:Date.now(),mono:performance.now()},lastRecorded=-Infinity;
      const draw = () => {
        const wall=Date.now(),mono=performance.now(),delta=(wall-previous.wall)-(mono-previous.mono);
        if(mono-lastRecorded>=1000||Math.abs(delta)>10){camera.timeSamples.push({wall,mono,delta,visibility:document.visibilityState,focus:document.hasFocus(),readyState:track.readyState,muted:track.muted});if(camera.timeSamples.length>4096)camera.timeSamples.shift();lastRecorded=mono;}previous={wall,mono};
        const elapsed = camera.startedAt === null ? 0 : performance.now() - camera.startedAt;
        // Explicit test inputs; each actual JPEG label remains whatever the real A returns.
        const sequence = [0, 2, 1, 2, 3, 2, 3, 4, 5, 3];
        const index = photoTail ? elapsed<100000?0:elapsed<120000?2:elapsed<220000?1:elapsed<240000?2:elapsed<340000?3:2
          : sequence[Math.min(sequence.length - 1, Math.floor(elapsed / 100000))];
        paint.drawImage(bitmaps[index], 0, 0);
        if (camera.sources.at(-1)?.index !== index) camera.sources.push({ index, url: images[index].url, pngHash: images[index].sha256, elapsed });
      };
      draw();const timer = setInterval(() => { if (track.readyState === "ended") { clearInterval(timer); for (const b of bitmaps) b.close(); } else draw(); }, 60);
      return stream;
    } });
  }, { wallOffset, images: fixture.images,photoTail });
  await studentContext.route("**/api/study-intervals/sync", async route => {
    const body = route.request().postData(), parsed = JSON.parse(body); requests.push({ path: "/api/study-intervals/sync", body, sha256: sha(body), batchId: parsed.batch.batchId, revision: parsed.batch.revision });
    const allowedForeign=parsed.batch.scope.planId===foreignAckPlanId&&currentAccount===foreignAckOwner?.accountId&&["facilityId","studentId","deviceId"].every(key=>parsed.batch.scope[key]===foreignAckOwner?.[key]);
    if(offline||parsed.batch.scope.studentId==="other"&&!allowedForeign||heldBatchIds.has(parsed.batch.batchId)||heldPlanIds.has(parsed.batch.scope.planId)){await route.abort("internetdisconnected");return;}
    const response = await route.fetch(); const text = await response.text(); responses.push({ batchId: parsed.batch.batchId, status: response.status(), body: JSON.parse(text) });
    if (dropSummary && response.ok()) { dropSummary = false; checks.push("actual_committed_summary_reply_dropped"); await write("lost-summary-reply.json", { request: parsed, response: JSON.parse(text), status: response.status() }); await route.abort("failed"); }
    else await route.fulfill({ response, body: text });
    await response.dispose();
  });
  student = studentContext.pages()[0] ?? await studentContext.newPage(); student.setDefaultTimeout(90000);
  student.on("pageerror", error => errors.push(redact(error.message)));
  student.on("close", () => console.info("WI07 student page closed")); student.on("crash", () => console.info("WI07 student page crashed"));
  student.on("response",async response=>{const path=new URL(response.url()).pathname;if(["/api/auth/session","/api/student-devices/register","/api/observations/capture-streams","/api/observations/clock/commit","/api/observations/capture-plan-policies"].includes(path)||path.endsWith("/connect")){try{const body=await response.json(),value=body.measurement??body.binding??body.policy??body;const proof={path,status:response.status(),at:Date.now()};for(const key of ["issuedAt","authenticatedAt","checkedAt","registeredAt","connectedAt","expiresAt","validFrom","validUntil","facilityId","studentId","deviceId","captureStreamId","clockSyncId","connectionRevision","registrationRevision","uncertaintyMs","maxDriftPpm","clientInstanceId","sessionId","sessionRevision"])if(Object.hasOwn(value,key))proof[key]=value[key];apiStatuses.push({wireProof:proof});await write("actual-wire-expiries.json",apiStatuses.filter(x=>x.wireProof));}catch{/* Non-200 has no valid expiry proof. */}}});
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
  const publicSession=contract.parseLoginSession(session.body);assert.ok(publicSession);assert.equal(publicSession.accountId,account);
  if(page===student)currentAccount=publicSession.accountId;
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
function preserveForeign(state){
  const actual=outboxRows(state);
  for(const witness of [foreignAckWitness,foreignWitness].filter(Boolean)){
    for(const frozen of witness.outbox){const row=actual.find(row=>row.id===frozen.batchId),original=outboxRows(witness.state).find(row=>row.id===frozen.batchId);assert.ok(row&&original);assert.deepEqual(row.owner,frozen.owner);assert.equal(contract.canonicalStudyInterval(row.value.submission),frozen.canonicalBody);for(const key of ["firstSavedAt","expiresAt"])assert.equal(row[key],original[key]);for(const key of ["bodyHash","batchContentHash","recentContentHash","deliveryExpiresAt"])assert.equal(row.value[key],original.value[key]);assert.deepEqual(row.value.batchReceipt,frozen.originalReceipt);assert.deepEqual(row.value.recentReceipt,frozen.originalRecentReceipt);}
    assert.deepEqual(planDetails(state,witness.planId),witness.details,"current_main_owner_must_not_rewrite_or_delete_foreign_native_details");
  }
}
async function verifiedCaptureStart(page,capture){
  const received=page.waitForResponse(r=>new URL(r.url()).pathname==="/api/observations/capture-plan-events"&&r.request().method()==="POST"&&r.request().postDataJSON().kind==="start");
  await capture.getByRole("button",{name:"사진 촬영 시작",exact:true}).click();const response=await received;assert.equal(response.status(),201);const body=await response.json();assert.equal(body.receipt.verification,"verified");return response.request().postDataJSON().planId;
}
async function studyCommand(kind){
  const study=student.getByRole("region",{name:"내 학습 시간",exact:true});
  const received=student.waitForResponse(r=>new URL(r.url()).pathname==="/api/study/session/commands"&&r.request().method()==="POST"&&r.request().postDataJSON().kind===kind);
  await study.getByRole("button",{name:kind==="start"?"학습 시작":"학습 종료",exact:true}).click();
  const response=await received,request=response.request().postDataJSON(),result=await response.json();
  assert.equal(response.status(),200);assert.ok(contract.validateStudySessionCommand(request).ok&&contract.validateStudySessionCommandResult(result).ok);
  assert.ok(result.status==="applied"||result.status==="duplicate");assert.equal(result.commandId,request.commandId);assert.equal(result.appliedRevision,request.expectedRevision+1);assert.equal(result.snapshot.revision,result.appliedRevision);
  const session=result.snapshot.session;assert.ok(session);assert.equal(result.sessionId,session.sessionId);assert.equal(session.deviceId,request.deviceId);assert.equal(session.writerInstanceId,request.clientInstanceId);
  for(const key of ["facilityId","studentId"])assert.equal(result.snapshot[key],request[key]);
  assert.equal(session.state,kind==="start"?"active":"ended");if(kind==="start")assert.equal(request.sessionId,null);else assert.equal(request.sessionId,session.sessionId);
  await study.locator(".student-study-status").getByText(kind==="start"?"학습 중":"학습 종료",{exact:true}).waitFor();
  assert.equal(await study.getByText(/다른 탭이나 기기에서 시작한 학습입니다/).count(),0,"command_must_belong_to_the_current_instance");
  currentStudyCommand={status:response.status(),request,result};return currentStudyCommand;
}
async function prepareOwner(account){
  await login(student,account);const capture=student.getByRole("region",{name:"내 학습 사진",exact:true}),studyStart=await studyCommand("start");
  const profile=await prepareCapture(capture);return {capture,profile,studyStart};
}
async function chooseNativeFolder(capture,prefix,allowCancel){
  for(let attempt=1;attempt<= (allowCancel?2:1);attempt++){
    await student.bringToFront();await student.evaluate(()=>{document.title="WI07 · 39722 · 개발 리허설";});
    const goFile=prefix+"-go-"+attempt+".json";
    const ready={origin,profile,phase:prefix,attempt,title:await student.title(),executablePath:process.env.RHV_CHROME_PATH,approvedFolder:fixture.approvedFolder,goFile,action:allowCancel&&attempt===1?"root identify exact39722 first; go then native Cancel":"root identify exact39722 first; go then choose only approved folder"};await write(prefix+"-window-ready.json",ready);await write("native-window-ready.json",ready);
    const go=await control(goFile,Infinity);assert.equal(go.origin,origin);assert.equal(go.attempt,attempt);
    await write("manual-waiting.json",{control:prefix+"-native-result"});await capture.getByRole("button",{name:"저장 폴더 선택",exact:true}).click();
    let waiting=true;const abort=async()=>{while(waiting){if(await exists("manual-abort.json"))throw Error("manual_native_gate_interrupted_by_parent");await delay(100);}};
    try{await Promise.race([student.waitForFunction(()=>{const value=document.querySelector(".capture-checks > span strong")?.textContent;return value==="준비됨"||value==="선택 필요"&&[...document.querySelectorAll("button")].some(b=>b.textContent==="저장 폴더 선택"&&!b.disabled);},null,{timeout:0}),abort()]);}finally{waiting=false;await unlink(resolve(output,"manual-waiting.json")).catch(error=>{if(error.code!=="ENOENT")throw error;});}
    if(await capture.locator(".capture-checks > span").first().getByText("준비됨",{exact:true}).count())return;
    assert.ok(allowCancel&&attempt===1,"selection_must_really_produce_folder_ready");await write(prefix+"-cancelled.json",{attempt,ui:await capture.innerText()});
  }
  throw Error("native_folder_selection_required");
}
async function prepareCapture(capture){
  const committed=student.waitForResponse(r=>new URL(r.url()).pathname==="/api/observations/clock/commit"&&r.request().method()==="POST");await capture.getByRole("button",{name:"촬영 준비",exact:true}).click();const response=await committed;assert.equal(response.status(),200);const measurement=(await response.json()).measurement;
  await capture.locator(".capture-checks > span").nth(3).getByText("준비됨",{exact:true}).waitFor();return measurement;
}
async function resumeOnline(owner,expectedStudy){
  // Register every waiter before the online event starts App auth revalidation and study reconnect.
  const authReply=student.waitForResponse(r=>new URL(r.url()).pathname==="/api/auth/session"&&r.request().method()==="GET");
  const connectionReply=student.waitForResponse(r=>new URL(r.url()).pathname===`/api/student-devices/${owner.deviceId}/connect`&&r.request().method()==="POST");
  const studyReply=student.waitForResponse(r=>new URL(r.url()).pathname==="/api/study/session/read"&&r.request().method()==="POST");
  offline=false;await studentContext.setOffline(false);
  const [a,c,s]=await Promise.all([authReply,connectionReply,studyReply]);assert.equal(a.status(),200);assert.equal(c.status(),200);assert.equal(s.status(),200);
  const auth=contract.parseLoginSession(await a.json()),connection=contract.parseDeviceConnectionView(await c.json()),request=s.request().postDataJSON(),read=await s.json();
  assert.ok(auth&&connection);assert.equal(auth.accountId,owner.accountId);assert.equal(connection.status,"connected");
  for(const key of ["facilityId","studentId","deviceId"])assert.equal(connection[key],owner[key]);
  assert.ok(contract.validateStudySessionQuery(request).ok&&contract.validateStudySessionReadResult(read).ok);assert.equal(read.status,"ok");
  const session=read.snapshot.session;assert.ok(session);assert.equal(session.state,"active");assert.equal(session.sessionId,expectedStudy.result.sessionId);assert.equal(session.deviceId,owner.deviceId);
  assert.equal(request.clientInstanceId,expectedStudy.request.clientInstanceId);assert.equal(session.writerInstanceId,request.clientInstanceId);
  for(const key of ["facilityId","studentId"]){assert.equal(request[key],owner[key]);assert.equal(read.snapshot[key],owner[key]);}
  const study=student.getByRole("region",{name:"내 학습 시간",exact:true});await study.locator(".student-study-status .ready").waitFor();await study.locator(".student-study-status").getByText("학습 중",{exact:true}).waitFor();assert.equal(await study.getByText(/다른 탭이나 기기에서 시작한 학습입니다/).count(),0);
  const capture=student.getByRole("region",{name:"내 학습 사진",exact:true});await student.waitForFunction(()=>[...document.querySelectorAll("button")].some(button=>button.textContent==="카메라 준비"&&!button.disabled));
  await write("online-authority-ready.json",{owner,auth,connection,request,read,heldBatchIds:[...heldBatchIds],heldPlanIds:[...heldPlanIds],ui:await study.innerText()});
  return capture;
}
function preparedWireProof(owner,expectedStudy,profile){
  const stream=apiStatuses.filter(row=>row.wireProof?.path==="/api/observations/capture-streams"&&row.wireProof.status===200).at(-1)?.wireProof;assert.ok(stream);
  for(const key of ["facilityId","studentId","deviceId"])assert.equal(stream[key],owner[key]);
  assert.equal(stream.sessionId,expectedStudy.result.sessionId);assert.equal(stream.clientInstanceId,expectedStudy.request.clientInstanceId);assert.equal(stream.sessionRevision,expectedStudy.result.snapshot.revision);assert.equal(stream.captureStreamId,profile.captureStreamId);assert.ok(contract.isServiceId(profile.clockSyncId));return {owner,stream,profile};
}
function storedPhotoClaims(state,owner){
  const result=[];
  for(const [name,db]of Object.entries(state))if(name.startsWith("rhv-interval-evidence-v1-"))for(const progress of db.progress??[]){
    const permit=contract.validateIntervalEvidencePermit(progress.permit);assert.ok(permit.ok);const p=permit.value;
    if(!["facilityId","studentId","deviceId"].every(key=>p[key]===owner[key])||progress.ack===null)continue;
    const ack=contract.validateIntervalEvidenceAck(progress.ack);assert.ok(ack.ok);assert.equal(ack.value.permitId,p.permitId);assert.equal(ack.value.evidenceId,p.evidenceId);assert.equal(ack.value.contentHash,p.contentHash);
    const sources=outboxRows(state).filter(row=>contract.canonicalStudyInterval(row.owner)===contract.canonicalStudyInterval(owner)&&hasCompleteIntervalAck(row,contract));
    const source=sources.find(row=>row.id===p.source.batchId&&row.value.batchContentHash===p.source.contentHash&&row.value.submission.batch.intervalId===p.source.intervalId&&row.value.submission.batch.revision===p.source.revision);assert.ok(source);
    assert.ok(source.value.submission.batch.candidates.some(candidate=>["captureId","evidenceId","contentHash","capturedAt","reason","episodeKey","mimeType","byteSize"].every(key=>candidate[key]===p[key])));
    result.push({permit:p,ack:ack.value});
  }
  assert.equal(new Set(result.map(row=>row.ack.assetId)).size,result.length);assert.equal(new Set(result.map(row=>row.ack.contentHash)).size,result.length);return result;
}
const localPlan=(state,id)=>Object.entries(state).filter(([name])=>name.startsWith("rhv-study-details-v1-")).flatMap(([,value])=>value.plans??[]).find(row=>row.start.planId===id);
async function finishPlan(capture,id,{ack=false,strictActive=false}={}){
  const stop=capture.getByRole("button",{name:"촬영 중지",exact:true});
  if(await stop.isEnabled())await stop.click();
  else {assert.equal(strictActive,false,"full_plan_must_not_silently_accept_an_automatic_early_STOP");await write("already-stopped-"+id+".json",{ui:await capture.innerText(),state:await snapshot(student)});}
  let state=await waitState(student,s=>!!localPlan(s,id)?.stop&&planOutbox(s,id).length>0&&planDetails(s,id).every(row=>row.analysis!==null||row.unavailableReason!==null),90000);
  assert.ok(localPlan(state,id).stop,"real_original_journal_STOP_required");
  if(ack)state=await waitState(student,s=>planOutbox(s,id).length>0&&planOutbox(s,id).every(row=>hasCompleteIntervalAck(row,contract)),150000);
  preserveForeign(state);return state;
}
async function shortPlan(capture,hold=false,ackOther=false){
  await capture.getByRole("button",{name:"카메라 준비",exact:true}).click();await student.evaluate(()=>{globalThis.__wi07SyntheticCamera.startedAt=performance.now();});
  const plan=await verifiedCaptureStart(student,capture);if(hold)heldPlanIds.add(plan);else if(ackOther){foreignAckPlanId=plan;foreignAckOwner={accountId:currentAccount,...expectedFolderOwner(currentStudyCommand.request)};}
  let state=await waitState(student,s=>planDetails(s,plan).some(row=>row.analysis?.submission.inferenceStatus==="success"),120000);assertActualAnalysis(planDetails(state,plan).find(row=>row.analysis?.submission.inferenceStatus==="success"),fixture.model,contract);
  state=await finishPlan(capture,plan,{ack:!hold&&(ackOther||planDetails(state,plan)[0].owner.studentId!=="other")});
  return {planId:plan,details:planDetails(state,plan),outbox:freezeOutbox(planOutbox(state,plan),contract),files:await compareFiles(state,plan),state};
}
async function logout(){const response=student.waitForResponse(r=>new URL(r.url()).pathname==="/api/auth/logout"&&r.request().method()==="POST");await student.getByRole("button",{name:"로그아웃",exact:true}).click();assert.equal((await response).status(),204);await student.getByLabel("아이디",{exact:true}).waitFor();}
async function loginRecoveryOwner(account,owner){
  const from=apiStatuses.length,registered=student.waitForResponse(r=>new URL(r.url()).pathname==="/api/student-devices/register"&&r.request().method()==="POST"),connected=student.waitForResponse(r=>new URL(r.url()).pathname===`/api/student-devices/${owner.deviceId}/connect`&&r.request().method()==="POST");
  await login(student,account);const [r,c]=await Promise.all([registered,connected]);assert.ok([200,201].includes(r.status()));assert.equal(c.status(),200);
  const registration=contract.parseDeviceRegistrationView(await r.json()),connection=contract.parseDeviceConnectionView(await c.json());assert.ok(registration&&connection);assert.equal(registration.status,"active");assert.equal(connection.status,"connected");
  for(const key of ["facilityId","studentId","deviceId"]){assert.equal(registration[key],owner[key]);assert.equal(connection[key],owner[key]);}
  assert.equal(apiStatuses.slice(from).filter(row=>row.path==="/api/study/session/commands").length,0);assert.equal(await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls),0);
  await write("recovery-owner-"+account+"-"+Date.now()+".json",{owner,registration,connection,newStudyCommands:0,cameraCalls:0});
}
async function folderProof(page,owner){return page.evaluate(async owner=>{
  const proofs=[];for(const {name}of await indexedDB.databases()){if(!name.startsWith("rhv-photos-v1-"))continue;const db=await new Promise((done,reject)=>{const q=indexedDB.open(name);q.onsuccess=()=>done(q.result);q.onerror=()=>reject(q.error);});
    const rows=await new Promise((done,reject)=>{const tx=db.transaction(["folders"],"readonly"),q=tx.objectStore("folders").getAll();q.onsuccess=()=>done(q.result);q.onerror=()=>reject(q.error);});db.close();
    for(const row of rows)if(["facilityId","studentId","deviceId"].every(k=>row.owner[k]===owner[k]))proofs.push({folderId:row.folderId,owner:row.owner,name:row.handle.name,kind:row.handle.kind,permission:await row.handle.queryPermission({mode:"readwrite"})});
  }return proofs;
},owner);}
const expectedFolderOwner=owner=>Object.fromEntries(["facilityId","studentId","deviceId"].map(key=>[key,owner[key]]));
async function currentWriterProof(owner,{expectEmptyOutbox=false}={}){
  assert.equal(currentStudyCommand?.request.kind,"start");const request=Object.fromEntries(["facilityId","studentId","deviceId","clientInstanceId"].map(key=>[key,currentStudyCommand.request[key]]));
  const read=await student.evaluate(async query=>{const csrf=await fetch("/api/auth/csrf"),token=await csrf.json();const response=await fetch("/api/study/session/read",{method:"POST",headers:{"Content-Type":"application/json",[token.headerName]:token.token},body:JSON.stringify(query)});return {csrfStatus:csrf.status,status:response.status,result:await response.json()};},request),result=read.result;
  assert.equal(read.csrfStatus,200);assert.equal(read.status,200);assert.ok(contract.validateStudySessionQuery(request).ok&&contract.validateStudySessionReadResult(result).ok);assert.equal(result.status,"ok");
  const session=result.snapshot.session;assert.ok(session);assert.equal(session.state,"active");assert.equal(session.writerInstanceId,request.clientInstanceId);
  for(const key of ["facilityId","studentId","deviceId"])assert.equal(request[key],owner[key]);
  for(const key of ["facilityId","studentId"])assert.equal(result.snapshot[key],owner[key]);assert.equal(session.deviceId,owner.deviceId);assert.equal(session.sessionId,currentStudyCommand.result.sessionId);
  const study=student.getByRole("region",{name:"내 학습 시간",exact:true});await study.locator(".student-study-status").getByText("학습 중",{exact:true}).waitFor();assert.equal(await study.getByText(/다른 탭이나 기기에서 시작한 학습입니다/).count(),0);
  await student.getByRole("region",{name:"내 학습 사진",exact:true}).locator(".capture-checks > span").nth(2).getByText("준비됨",{exact:true}).waitFor();
  const auth=await student.evaluate(async()=>{const r=await fetch("/api/auth/session");return {status:r.status,body:await r.json()};});assert.equal(auth.status,200);const publicAuth=contract.parseLoginSession(auth.body);assert.ok(publicAuth);assert.equal(publicAuth.accountId,owner.accountId);
  const rows=outboxRows(await snapshot(student)).filter(row=>["facilityId","studentId","deviceId"].every(key=>row.owner[key]===owner[key]));if(expectEmptyOutbox)assert.equal(rows.length,0,"prelong_main_outbox_must_still_be_exactly_empty");else assert.ok(rows.length);for(const row of rows)assert.deepEqual(row.owner,owner);
  const stream=apiStatuses.filter(r=>r.wireProof?.path==="/api/observations/capture-streams"&&r.wireProof.status===200).at(-1)?.wireProof,clock=apiStatuses.filter(r=>r.wireProof?.path==="/api/observations/clock/commit"&&r.wireProof.status===200).at(-1)?.wireProof;
  assert.ok(stream&&clock);assert.equal(stream.sessionId,session.sessionId);assert.equal(stream.clientInstanceId,request.clientInstanceId);assert.equal(stream.sessionRevision,result.snapshot.revision);assert.equal(clock.captureStreamId,stream.captureStreamId);
  return {identity:{...owner,documentTimeOrigin:await student.evaluate(()=>performance.timeOrigin),clientInstanceId:request.clientInstanceId,sessionId:session.sessionId,sessionRevision:result.snapshot.revision,captureStreamId:stream.captureStreamId,clockSyncId:clock.clockSyncId},auth,request,result,stream,clock,outboxOwners:rows.map(row=>({id:row.id,owner:row.owner}))};
}
async function regrantOriginalFolder(owner,exercise=true,{preserveWriter=false,expectEmptyOutbox=false}={}){
  let proofs=await folderProof(student,owner);assert.equal(proofs.length,1);assert.equal(proofs[0].name,"test-folder");const original=proofs[0];
  assert.deepEqual(original.owner,expectedFolderOwner(owner));
  if(original.permission==="granted"&&!exercise)return original;
  let beforeWriter=null;if(preserveWriter){assert.equal(exercise,false);assert.notEqual(original.permission,"granted");beforeWriter=await currentWriterProof(owner,{expectEmptyOutbox});}
  const round=++permissionRound,revokeDone="native-revoke-done-"+round+".json",regrantGo="native-regrant-go-"+round+".json";
  if(original.permission==="granted"){
    await student.bringToFront();const expectedPayload={origin,owner,sequence:round,action:"revoke-completed"},ready={origin,profile,phase:"revoke-real-permission",owner,original,sequence:round,goFile:revokeDone,expectedPayload,action:"Root CUA in THIS owned CFT profile must revoke only the approved39722 folder grant through real Chrome site/file-editing UI, then return to exact App; do not edit IDB or emulate permissions"};await write("native-revoke-window-ready-"+round+".json",ready);await write("native-revoke-window-ready.json",ready);
    assert.deepEqual(await control(revokeDone,Infinity),expectedPayload);proofs=await folderProof(student,owner);assert.notEqual(proofs[0].permission,"granted","actual_native_permission_revocation_required");
  }
  if(!preserveWriter)await student.reload();const capture=student.getByRole("region",{name:"내 학습 사진",exact:true});
  if(preserveWriter)await capture.locator(".capture-checks > span").first().getByText("권한 필요",{exact:true}).waitFor();
  await capture.getByRole("button",{name:"폴더 권한 허용",exact:true}).waitFor();
  await student.bringToFront();const expectedPayload={origin,owner,sequence:round,action:"regrant"},ready={origin,profile,phase:"regrant-original-handle",owner,original,sequence:round,goFile:regrantGo,expectedPayload,resultFile:"native-regrant-result-"+round+".json",denialPayload:{origin,owner,sequence:round,outcome:"denied"},action:"Root CUA bind exactApp/39722 before go; allow only original test-folder; on real denial/cancel write resultFile with exact origin/owner/sequence and outcome denied or cancelled"};await write("native-regrant-window-ready-"+round+".json",ready);await write("native-regrant-window-ready.json",ready);
  const go=await control(regrantGo,Infinity);assert.deepEqual(go,expectedPayload);await write("manual-waiting.json",{control:"native-regrant-result"});await capture.getByRole("button",{name:"폴더 권한 허용",exact:true}).click();
  let waiting=true;const aborted=async()=>{while(waiting){
    if(await exists("manual-abort.json"))throw Error("manual_native_gate_interrupted_by_parent");
    const resultFile="native-regrant-result-"+round+".json";
    if(await exists(resultFile)){const answer=JSON.parse(await readFile(resolve(output,resultFile),"utf8"));assert.equal(answer.origin,origin);assert.deepEqual(answer.owner,owner);assert.equal(answer.sequence,round);assert.ok(["denied","cancelled"].includes(answer.outcome));throw Error("actual_native_permission_"+answer.outcome);}
    const current=await folderProof(student,owner);if(current[0]?.permission==="denied")throw Error("actual_native_permission_denied");await delay(100);
  }};
  try{await Promise.race([capture.locator(".capture-checks > span").first().getByText("준비됨",{exact:true}).waitFor({timeout:0}),aborted()]);}finally{waiting=false;await unlink(resolve(output,"manual-waiting.json")).catch(error=>{if(error.code!=="ENOENT")throw error;});}proofs=await folderProof(student,owner);assert.equal(proofs.length,1);assert.equal(proofs[0].permission,"granted");assert.equal(proofs[0].folderId,original.folderId);assert.deepEqual(proofs[0].owner,original.owner);
  if(preserveWriter){const afterWriter=await currentWriterProof(owner,{expectEmptyOutbox});assert.deepEqual(afterWriter.identity,beforeWriter.identity,"prelong_regrant_must_preserve_current_writer_session_stream_and_clock");assert.deepEqual(afterWriter.outboxOwners,beforeWriter.outboxOwners);await write("native-preserved-writer-"+round+".json",{expectEmptyOutbox,before:beforeWriter,after:afterWriter,originalFolder:original,restoredFolder:proofs[0]});}
  preserveForeign(await snapshot(student));await write("native-regrant-complete.json",{before:original,after:proofs[0],ui:await capture.innerText()});
}
async function jsonGet(page,path){return page.evaluate(async path=>{const response=await fetch(path);return {status:response.status,proof:response.headers.get("X-RHV-Directory-Version"),body:await response.json()};},path);}
async function binaryGet(page,path){return page.evaluate(async path=>{const response=await fetch(path),bytes=await response.arrayBuffer();return {status:response.status,mime:response.headers.get("Content-Type"),hash:Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",bytes)),n=>n.toString(16).padStart(2,"0")).join(""),bytes:bytes.byteLength};},path);}
async function teacherAt(phase, revision) {
  if (!teacherBrowser) { teacherBrowser = await chromium.launch({ executablePath: process.env.RHV_CHROME_PATH, headless: true }); teacherContext = await teacherBrowser.newContext(); }
  if(teacher&&!teacher.isClosed())await teacher.close();
  await teacherContext.clearCookies(); teacher = await teacherContext.newPage(); teacher.setDefaultTimeout(45000);
  teacher.on("pageerror",error=>teacherDiagnostic({kind:"pageerror",at:Date.now(),message:redact(error.message)}));
  teacher.on("console",message=>{if(["error","warning"].includes(message.type()))teacherDiagnostic({kind:"console",at:Date.now(),type:message.type(),message:redact(message.text())});});
  teacher.on("requestfailed",request=>teacherDiagnostic({kind:"requestfailed",at:Date.now(),path:new URL(request.url()).pathname,method:request.method(),error:request.failure()?.errorText}));
  teacher.on("response",response=>{const path=new URL(response.url()).pathname;if(path.startsWith("/api/")){const headers=response.headers();teacherDiagnostic({kind:"response",at:Date.now(),path,status:response.status(),mime:headers["content-type"],bytes:headers["content-length"],directoryVersion:headers["x-rhv-directory-version"],retryAfter:headers["retry-after"]});}});
  const offset = phase.serverNow - Date.now(); await teacher.addInitScript(offset => { const native = Date.now.bind(Date); Date.now = () => native() + offset; }, offset);
  await teacher.goto(origin); await login(teacher, "teacher");
  const daily = teacher.getByRole("region", { name: "교사 일일 보고", exact: true }); await daily.getByLabel("운영일", { exact: true }).fill(fixture.day); await daily.getByRole("button", { name: "보고 조회", exact: true }).click();
  await daily.getByRole("button", { name: new RegExp(`^Student · 발행본 ${revision} · `) }).click();
  return daily.getByRole("region", { name: "학생 보고", exact: true });
}
async function reportPhotos(phase,revision,files,state){
  const detail=await teacherAt(phase,revision),target=phase.report.target;let photos;const deadline=performance.now()+150000;
  do{photos=await jsonGet(teacher,contract.reportIntervalEvidenceListPath(target));assert.equal(photos.status,200);if(photos.body.refs.length===3)break;assert.ok(performance.now()<deadline,"three_actual_successful_selected_assets_required");await delay(500);}while(photos.body.refs.length!==3);
  assert.ok(contract.validateReportIntervalEvidenceList(photos.body).ok);assert.deepEqual(photos.body.target,target);assert.equal(photos.body.refs.length,3);
  const selected=phase.report.sourceManifest.selected,bodies=outboxRows(state).map(row=>row.value.submission.batch),eligible=bodies.filter(batch=>selected.some(source=>source.batchId===batch.batchId&&source.contentHash===sha(contract.canonicalStudyInterval(batch)))).flatMap(batch=>batch.candidates);
  const hashes=await assertReportPhotos(detail,target,photos.body.refs,files,eligible);
  return {detail,target,refs:photos.body.refs,imageHashes:hashes};
}
async function assertReportPhotos(detail,target,refs,files,eligible){
  for(const ref of refs){const file=files.find(file=>file.ref.evidenceId===ref.evidenceId&&file.hash===ref.contentHash&&file.ref.capturedAt===ref.capturedAt);assert.ok(file,"exact_report_asset_must_be_one_original_OS_JPEG");assert.ok(eligible.some(c=>c.evidenceId===ref.evidenceId&&c.contentHash===ref.contentHash&&c.capturedAt===ref.capturedAt&&c.byteSize===file.bytes));}
  // Let the actual UI finish its reads before diagnostic GETs consume server read slots.
  const images=detail.getByRole("img",{name:"선정된 관찰 근거 사진",exact:true});await images.nth(2).waitFor();assert.equal(await images.count(),3);const hashes=[];
  for(let i=0;i<3;i++){await images.nth(i).evaluate(img=>img.decode());hashes.push((await binaryGet(teacher,await images.nth(i).getAttribute("src"))).hash);}assert.deepEqual(hashes.sort(),refs.map(ref=>ref.contentHash).sort());
  for(const ref of refs){const file=files.find(file=>file.ref.evidenceId===ref.evidenceId);const bytes=await binaryGet(teacher,contract.reportIntervalEvidenceAssetPath(target,ref));assert.equal(bytes.status,200);assert.equal(bytes.mime,"image/jpeg");assert.equal(bytes.hash,file.hash);assert.equal(bytes.bytes,file.bytes);}
  return hashes;
}
// Targeted remaining AC14 transitions. No full-quarter or three-photo capture claim.
async function continuationFlow(){
  const other=await prepareOwner("other");await chooseNativeFolder(other.capture,"native-foreign-picker",false);
  foreignAckWitness=await shortPlan(other.capture,false,true);assert.ok(foreignAckWitness.outbox.every(row=>row.originalReceipt&&row.originalRecentReceipt));
  const lost=await control("lost-summary-reply.json"),recovered=planOutbox(foreignAckWitness.state,foreignAckWitness.planId).find(row=>row.id===lost.request.batch.batchId);assert.ok(recovered);assert.deepEqual(recovered.value.batchReceipt,lost.response.batch.receipt);assert.deepEqual(recovered.value.recentReceipt,lost.response.recentState.receipt);
  foreignWitness=await shortPlan(other.capture,true);assert.ok(foreignWitness.outbox.every(row=>row.originalReceipt===null&&row.originalRecentReceipt===null));await write("foreign-ack-loss-witness.json",foreignAckWitness);await write("foreign-owner-witness.json",foreignWitness);await logout();preserveForeign(await snapshot(student));
  const prepared=await prepareOwner("student"),capture=prepared.capture,owner={accountId:"student",...expectedFolderOwner(prepared.studyStart.request)};captureProfile=prepared.profile;assert.notEqual(owner.deviceId,foreignWitness.outbox[0].owner.deviceId);
  await chooseNativeFolder(capture,"native-main-picker",false);await write("native-folder-ready.json",{owner,photos:0,continuationOnly:true,approvedFolder:fixture.approvedFolder,ui:await capture.innerText()});await student.screenshot({path:resolve(output,"native-folder-ready.png"),fullPage:true});assert.equal((await control("native-folder-observed.json",Infinity)).observed,true);
  await capture.getByRole("button",{name:"카메라 준비",exact:true}).click();await student.evaluate(()=>{globalThis.__wi07SyntheticCamera.startedAt=performance.now();});mainPlanId=await verifiedCaptureStart(student,capture);heldPlanIds.add(mainPlanId);
  let state=await waitState(student,s=>planDetails(s,mainPlanId).some(row=>row.analysis?.submission.inferenceStatus==="success"),120000);for(const row of planDetails(state,mainPlanId))if(row.analysis)assertActualAnalysis(row,fixture.model,contract);
  offline=true;await studentContext.setOffline(true);state=await finishPlan(capture,mainPlanId);frozenCore=freezeOutbox(planOutbox(state,mainPlanId),contract);assert.ok(frozenCore.every(row=>row.originalReceipt===null&&row.originalRecentReceipt===null));for(const row of frozenCore)heldBatchIds.add(row.batchId);
  const files=await compareFiles(state,mainPlanId),details=planDetails(state,mainPlanId);expiryFrozen=foreignWitness.outbox;
  await write("capture-stopped.json",{continuationOnly:true,owner,mainPlanId,frozenCore,warmupFrozen:foreignAckWitness.outbox,expiryFrozen,captureProfile,details,files,lastLocalExpiry:Math.max(...details.map(row=>row.expiresAt),...files.map(row=>Date.parse(row.ref.localExpiresAt)))});await studentContext.close();studentContext=null;
  const first=await control("first-published.json"),firstDetail=await teacherAt(first,1);await firstDetail.getByRole("button",{name:"이 발행본 확인",exact:true}).click();await firstDetail.getByText(/내 확인 완료/).waitFor();await write("first-confirmed.json",{target:first.report.target,text:await firstDetail.innerText()});
  const reconnect=await control("reconnect.json");assert.ok(reconnect.serverNow>Date.parse(captureProfile.validUntil));for(const row of frozenCore)heldBatchIds.delete(row.batchId);heldPlanIds.delete(mainPlanId);assert.ok(heldPlanIds.has(foreignWitness.planId));offline=false;await launchStudent(reconnect.serverNow,undefined,true);await loginRecoveryOwner("student",owner);
  state=await waitState(student,s=>frozenCore.every(old=>outboxRows(s).some(row=>row.id===old.batchId&&hasCompleteIntervalAck(row,contract))),150000);assertFrozenRecovery(frozenCore,outboxRows(state),{firstCutoff:fixture.firstCutoff,secondCutoff:fixture.secondCutoff,profileValidUntil:captureProfile.validUntil,lost,requests},contract);assert.deepEqual(planDetails(state,mainPlanId),details);assert.equal(await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls),0);preserveForeign(state);await write("recovered.json",{state,original:frozenCore,outbox:outboxRows(state)});
  const second=await control("second-published.json"),detail=await teacherAt(second,2);assert.equal(second.report.target.revision,2);const listing=await jsonGet(teacher,contract.reportIntervalEvidenceListPath(second.report.target));assert.equal(listing.status,200);assert.equal(listing.body.refs.length,0);await detail.getByText(/^현재 서버에서 조회할 수 있는 선정 사진이 없습니다/).waitFor();await write("second-checked.json",{continuationOnly:true,target:second.report.target,refs:[],text:await detail.innerText()});await studentContext.close();studentContext=null;
  const delivery=await control("outbox-expiry.json");await launchStudent(delivery.serverNow,undefined,true);await loginRecoveryOwner("other",foreignWitness.outbox[0].owner);state=await waitState(student,s=>expiryFrozen.every(old=>outboxRows(s).some(row=>row.id===old.batchId&&row.value.state==="expired"&&row.value.batchReceipt===null)),90000);preserveForeign(state);assert.equal(await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls),0);assert.match(await student.getByRole("region",{name:"내 학습 사진",exact:true}).innerText(),/기한 종료 [1-9]/);await studentContext.close();studentContext=null;
  await launchStudent(delivery.serverNow,undefined,true);await loginRecoveryOwner("student",owner);state=await waitState(student,s=>frozenCore.every(old=>outboxRows(s).some(row=>row.id===old.batchId&&hasCompleteIntervalAck(row,contract))),90000);preserveForeign(state);assert.equal(await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls),0);await write("outbox-expiry-checked.json",{continuationOnly:true,state,neverACK:expiryFrozen,returnedMainWithoutCapture:true});await studentContext.close();studentContext=null;
  const retention=await control("expiry.json");await launchStudent(retention.serverNow,undefined,true);await loginRecoveryOwner("student",owner);await regrantOriginalFolder(owner,false);await student.getByRole("button",{name:"지난 사진 정리 다시 확인",exact:true}).click();state=await waitState(student,s=>detailRows(s).filter(row=>row.owner.accountId===owner.accountId).length===0,90000);preserveForeign(state);
  for(const file of files)assert.equal(await access(resolve(fixture.approvedFolder,file.filename)).then(()=>true,()=>false),false);for(const file of [...foreignAckWitness.files,...foreignWitness.files])assert.equal(sha(await readFile(resolve(fixture.approvedFolder,file.filename))),file.hash);
  assert.equal(await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls),0);const retained=await teacherAt(retention,2);await write("expiry-checked.json",{continuationOnly:true,mainDetails:0,foreignPreserved:true,noNewCameraOnRecovery:true,state,reportText:await retained.innerText()});checks.push("short_actual_App_A_offline22_firstlate_after_profile_expiry_changed02_original_confirmation_foreign_delivery_expiry_owner_OS_cleanup");
}
async function scopedFlow(){
  const prepared=await prepareOwner("student");let capture=prepared.capture;const owner={accountId:"student",...expectedFolderOwner(prepared.studyStart.request)};
  await chooseNativeFolder(capture,"native-main-picker",false);await write("native-folder-ready.json",{owner,photos:0,scoped:fixture.mode,approvedFolder:fixture.approvedFolder,ui:await capture.innerText()});await student.screenshot({path:resolve(output,"native-folder-ready.png"),fullPage:true});assert.equal((await control("native-folder-observed.json",Infinity)).observed,true);
  await capture.getByRole("button",{name:"카메라 준비",exact:true}).click();await student.evaluate(()=>{globalThis.__wi07SyntheticCamera.startedAt=performance.now();});const elapsedStart=performance.now(),plan=await verifiedCaptureStart(student,capture);let state;
  if(!photoTail){
    state=await waitState(student,s=>planDetails(s,plan).some(row=>row.analysis?.submission.inferenceStatus==="success"),120000);for(const row of planDetails(state,plan))if(row.analysis)assertActualAnalysis(row,fixture.model,contract);
    offline=true;await studentContext.setOffline(true);state=await finishPlan(capture,plan);const original=freezeOutbox(planOutbox(state,plan),contract),details=planDetails(state,plan),files=await compareFiles(state,plan);assert.ok(original.some(row=>row.originalReceipt===null));
    capture=await resumeOnline(owner,prepared.studyStart);const profile=await prepareCapture(capture);assert.notEqual(profile.clockSyncId,prepared.profile.clockSyncId);await write("online-protocol-ready.json",preparedWireProof(owner,prepared.studyStart,profile));const cameraCalls=await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls);assert.equal(cameraCalls,1);
    state=await waitState(student,s=>original.every(old=>outboxRows(s).some(row=>row.id===old.batchId&&hasCompleteIntervalAck(row,contract))),150000);assert.deepEqual(planDetails(state,plan),details);
    for(const old of original){const row=outboxRows(state).find(row=>row.id===old.batchId);assert.deepEqual(row.owner,old.owner);assert.equal(contract.canonicalStudyInterval(row.value.submission),old.canonicalBody);}
    await write("scoped-offline-resume.json",{owner,original,outbox:planOutbox(state,plan),details,files,oldProfile:prepared.profile,newProfile:profile,ui:await capture.innerText()});await write("capture-stopped.json",{mode:fixture.mode,owner,planId:plan,files,outbox:planOutbox(state,plan)});checks.push("scoped_actual_offline_STOP_online_authority_then_public_prepare_and_original_ACK");return;
  }
  const trace=[];while(performance.now()-elapsedStart<340000){const label=await capture.locator(".capture-pill").innerText();trace.push({elapsedMs:performance.now()-elapsedStart,label});assert.equal(label,"촬영 중","scoped_photo_tail_requires_continuous_real_capture");await delay(1000);}
  state=await finishPlan(capture,plan,{ack:true,strictActive:true});for(const row of planDetails(state,plan))assertActualAnalysis(row,fixture.model,contract);
  state=await waitState(student,s=>storedPhotoClaims(s,owner).length===3,150000);const files=await compareFiles(state,plan),details=planDetails(state,plan),claims=storedPhotoClaims(state,owner),frozen=freezeOutbox(planOutbox(state,plan),contract);assert.equal(new Set(claims.map(row=>row.ack.contentHash)).size,3);
  await write("capture-stopped.json",{mode:fixture.mode,owner,planId:plan,files,details,frozen,claims,trace,elapsedMs:performance.now()-elapsedStart,lastLocalExpiry:Math.max(...details.map(row=>row.expiresAt),...files.map(file=>Date.parse(file.ref.localExpiresAt)))});
  const published=await control("photo-tail-published.json"),proof=await reportPhotos(published,1,files,state);await proof.detail.getByRole("button",{name:"이 발행본 확인",exact:true}).click();await proof.detail.getByText(/내 확인 완료/).waitFor();await studentContext.close();studentContext=null;await write("photo-tail-checked.json",{target:proof.target,refs:proof.refs,imageHashes:proof.imageHashes,firstConfirmation:true});
  const retention=await control("expiry.json");await launchStudent(retention.serverNow,undefined,true);await loginRecoveryOwner("student",owner);await regrantOriginalFolder(owner,false);await student.getByRole("button",{name:"지난 사진 정리 다시 확인",exact:true}).click();
  state=await waitState(student,s=>detailRows(s).filter(row=>row.owner.accountId===owner.accountId).length===0,90000);for(const file of files)assert.equal(await access(resolve(fixture.approvedFolder,file.filename)).then(()=>true,()=>false),false);
  const detail=await teacherAt(retention,1);for(const ref of proof.refs)assert.equal((await binaryGet(teacher,contract.reportIntervalEvidenceAssetPath(proof.target,ref))).status,410);
  await write("expiry-checked.json",{scoped:true,mainDetails:0,refs:proof.refs,expiredGET410:true,state,reportText:await detail.innerText()});checks.push("scoped_real_repeated_A_candidates_three_OS_asset_report_images_confirmation_and_seven_day_expiry");
}
try {
  process.env.VITE_STUDENT_INTERVAL_SYNC="true";process.env.VITE_STUDY_MODEL_MANIFEST_URL=fixture.manifestUrl;
  server=await createServer({root:frontend,configFile:resolve(frontend,"vite.config.ts"),publicDir:fixture.publicRoot,cacheDir:resolve(output,"vite-cache"),server:{host:"127.0.0.1",port:39722,strictPort:true,hmr:false,proxy:{"/api":{target:`http://127.0.0.1:${springPort}`,changeOrigin:false}}}});
  await server.listen();await launchStudent(fixture.serverNow,fixture.wallOffsetMs);
  if(continuation)await continuationFlow();else if(scoped)await scopedFlow();else{
  if(full){
    const other=await prepareOwner("other");await chooseNativeFolder(other.capture,"native-foreign-picker",true);
    foreignAckWitness=await shortPlan(other.capture,false,true);assert.ok(foreignAckWitness.outbox.every(row=>row.originalReceipt&&row.originalRecentReceipt));
    const lost=await control("lost-summary-reply.json");assert.equal(lost.request.batch.scope.planId,foreignAckWitness.planId);const recovered=planOutbox(foreignAckWitness.state,foreignAckWitness.planId).find(row=>row.id===lost.request.batch.batchId);assert.ok(recovered);assert.deepEqual(recovered.value.batchReceipt,lost.response.batch.receipt);assert.deepEqual(recovered.value.recentReceipt,lost.response.recentState.receipt);
    const retries=requests.filter(row=>row.batchId===recovered.id);assert.ok(retries.length>=2);assert.ok(retries.every(row=>row.body===retries[0].body));const duplicate=responses.find(row=>row.batchId===recovered.id&&row.status===200&&row.body.batch.status==="duplicate"&&row.body.recentState.status==="duplicate");assert.ok(duplicate);assert.deepEqual(duplicate.body.batch.receipt,lost.response.batch.receipt);assert.deepEqual(duplicate.body.recentState.receipt,lost.response.recentState.receipt);await write("foreign-ack-loss-witness.json",foreignAckWitness);
    foreignWitness=await shortPlan(other.capture,true);assert.notEqual(foreignWitness.planId,foreignAckWitness.planId);assert.ok(foreignWitness.outbox.every(row=>row.originalReceipt===null&&row.originalRecentReceipt===null));for(const row of foreignWitness.outbox)assert.deepEqual(row.owner,foreignAckOwner);await write("foreign-owner-witness.json",foreignWitness);
    await logout();preserveForeign(await snapshot(student));checks.push("real_other_account_device_native_index_and_JPEG_created_without_ACK");
  }
  const prepared=await prepareOwner("student");let capture=prepared.capture;captureProfile=prepared.profile;
  const connection=apiStatuses.filter(r=>r.wireProof?.path.endsWith("/connect")&&r.wireProof.status===200).at(-1)?.wireProof;assert.ok(connection?.deviceId);
  const owner={accountId:"student",facilityId:"facility",studentId:"student",deviceId:connection.deviceId};
  if(full){assert.notEqual(owner.deviceId,foreignWitness.outbox[0].owner.deviceId);const beforeMain=await snapshot(student);preserveForeign(beforeMain);assert.equal(detailRows(beforeMain).filter(row=>row.owner.accountId===owner.accountId&&row.owner.deviceId===owner.deviceId).length,0);assert.equal((await folderProof(student,owner)).length,0);assert.match(await capture.innerText(),/기기 상세 저장 0건/);await capture.locator(".capture-checks > span").first().getByText("선택 필요",{exact:true}).waitFor();}
  await write("pre-picker.json",{owner,profile:captureProfile,ui:await capture.innerText(),model:fixture.model,researchOnly:true,crossOriginIsolated:await student.evaluate(()=>globalThis.crossOriginIsolated)});
  await chooseNativeFolder(capture,"native-main-picker",!full);
  // Complete the short producer/STOP/ACK before manual observation: no ongoing capture is parked at a CUA gate.
  if(!full){
  const warmup=await shortPlan(capture);await write("first-native-jpeg.json",{files:warmup.files,details:warmup.details,planId:warmup.planId,stop:localPlan(warmup.state,warmup.planId).stop,outbox:warmup.outbox,ui:await capture.innerText(),camera:await student.evaluate(()=>globalThis.__wi07SyntheticCamera)});
  await student.screenshot({path:resolve(output,"first-native-jpeg.png"),fullPage:true});checks.push("actual_default_App_A_success_exact_JPEG_nativeIDB_and_real_STOP_ACK");
  assert.equal((await control("native-picker-observed.json",Infinity)).observed,true);
    assert.ok(planOutbox(warmup.state,warmup.planId).every(row=>row.value.submission.batch.candidates.length===0));
    await write("native-after-stop.json",warmup.state);await write("capture-stopped.json",{offline:false,detailCount:warmup.details.length,files:warmup.files,outbox:warmup.outbox,planId:warmup.planId,stop:localPlan(warmup.state,warmup.planId).stop,actualCamera:await student.evaluate(()=>globalThis.__wi07SyntheticCamera)});
    checks.push("research_unverified_no_auto_photo_focus_or_B_promotion");
  }else{
    // End the observation-free main study before reload; no main warmup batch or alignment gap is created.
    const beforeLong=await snapshot(student);assert.equal(detailRows(beforeLong).filter(row=>row.owner.accountId===owner.accountId).length,0);assert.equal(outboxRows(beforeLong).filter(row=>row.owner.accountId===owner.accountId).length,0);
    await write("native-folder-ready.json",{owner,photos:0,approvedFolder:fixture.approvedFolder,ui:await capture.innerText()});await student.screenshot({path:resolve(output,"native-folder-ready.png"),fullPage:true});assert.equal((await control("native-folder-observed.json",Infinity)).observed,true);
    const originalFolder=(await folderProof(student,owner))[0];assert.ok(originalFolder);assert.deepEqual(originalFolder.owner,expectedFolderOwner(owner));
    const ended=await studyCommand("end");assert.equal(ended.request.clientInstanceId,prepared.studyStart.request.clientInstanceId);assert.equal(ended.result.sessionId,prepared.studyStart.result.sessionId);
    await write("warmup-study-ended.json",{ended,originalFolder,mainCaptureCount:0,ui:await student.getByRole("region",{name:"내 학습 시간",exact:true}).innerText()});
    // Wait naturally, then obtain a genuinely renewed connection/stream/profile before calibration and START.
    // No wall clock is changed during either short or long capture.
    const current=await student.evaluate(()=>Date.now()),nextQuarter=Math.ceil((current+90000)/900000)*900000,startAt=nextQuarter-15000;assert.ok(startAt+1000000<Date.parse(fixture.firstCutoff),"too_late_for_full_quarter_recreate_fixture_before_long_START");
    while(await student.evaluate(()=>Date.now())<startAt-60000)await delay(200);
    await student.reload();await student.getByRole("heading",{name:"반갑습니다.",exact:true}).waitFor();capture=student.getByRole("region",{name:"내 학습 사진",exact:true});
    await student.getByRole("region",{name:"내 학습 시간",exact:true}).getByRole("button",{name:"학습 시작",exact:true}).waitFor();
    const restarted=await studyCommand("start");assert.notEqual(restarted.request.clientInstanceId,ended.request.clientInstanceId);assert.notEqual(restarted.result.sessionId,ended.result.sessionId);
    for(const key of ["facilityId","studentId","deviceId"])assert.equal(restarted.request[key],owner[key]);
    await write("long-study-restarted.json",{ended,restarted,owner,ui:await student.getByRole("region",{name:"내 학습 시간",exact:true}).innerText()});
    await capture.getByRole("button",{name:"촬영 준비",exact:true}).waitFor();captureProfile=await prepareCapture(capture);
    let folder=await folderProof(student,owner);assert.equal(folder.length,1);assert.equal(folder[0].folderId,originalFolder.folderId);assert.deepEqual(folder[0].owner,expectedFolderOwner(owner));
    if(folder[0].permission!=="granted"){await regrantOriginalFolder(owner,false,{preserveWriter:true,expectEmptyOutbox:true});folder=await folderProof(student,owner);assert.equal(folder.length,1);assert.equal(folder[0].permission,"granted");}
    await capture.getByRole("button",{name:"카메라 준비",exact:true}).click();
    const activeConnection=apiStatuses.filter(r=>r.wireProof?.path.endsWith("/connect")&&r.wireProof.status===200).at(-1).wireProof;
    const stream=apiStatuses.filter(r=>r.wireProof?.path==="/api/observations/capture-streams"&&r.wireProof.status===200).at(-1).wireProof;
    assert.equal(stream.sessionId,restarted.result.sessionId);assert.equal(stream.clientInstanceId,restarted.request.clientInstanceId);assert.equal(stream.sessionRevision,restarted.result.snapshot.revision);assert.equal(stream.captureStreamId,captureProfile.captureStreamId);
    assert.notEqual(stream.captureStreamId,prepared.profile.captureStreamId);assert.notEqual(captureProfile.clockSyncId,prepared.profile.clockSyncId);
    await write("long-current-binding-ready.json",{owner,restarted,stream,captureProfile,folder:folder[0],activeConnection});
    assert.equal(activeConnection.deviceId,owner.deviceId);assert.ok(startAt+1000000<Date.parse(captureProfile.validUntil));assert.ok(startAt+1000000<Date.parse(stream.validUntil));
    assert.ok(startAt+1000000<Date.parse(activeConnection.checkedAt)+(Date.parse(activeConnection.expiresAt)-Date.parse(activeConnection.checkedAt))/2,"full_run_must_fit_before_real_half_lease_renewal");
    assert.ok(await student.evaluate(()=>Date.now())<startAt,"fresh_preparation_missed_alignment_do_not_backdate_START");while(await student.evaluate(()=>Date.now())<startAt)await delay(100);
    await student.evaluate(()=>{globalThis.__wi07SyntheticCamera.startedAt=performance.now();});const elapsedStart=performance.now();mainPlanId=await verifiedCaptureStart(student,capture);
    const activeTrace=[];let firstJpeg=false,lastNative=null,secured=null,securedAt=null,lastScan=-Infinity;
    while(performance.now()-elapsedStart<1000000){const elapsedMs=performance.now()-elapsedStart,label=await capture.locator(".capture-pill").innerText();activeTrace.push({elapsedMs,label});if(label!=="촬영 중"){await write("full-early-stop.json",{activeTrace,state:await snapshot(student),camera:await student.evaluate(()=>globalThis.__wi07SyntheticCamera),ui:await capture.innerText()});throw Error("full_capture_early_STOP_is_not_a_completed_quarter");}
      if(!firstJpeg||elapsedMs-lastScan>=5000){lastNative=await snapshot(student);lastScan=elapsedMs;const rows=planDetails(lastNative,mainPlanId);if(!firstJpeg&&rows.some(row=>row.analysis)){const first=rows.slice().sort((a,b)=>a.slotOrdinal-b.slotOrdinal)[0];assertActualAnalysis(first,fixture.model,contract);await write("first-main-long-jpeg.json",{detail:first,files:await compareFiles(lastNative,mainPlanId),elapsedMs});await student.screenshot({path:resolve(output,"first-main-long-jpeg.png"),fullPage:true});firstJpeg=true;checks.push("actual_first_main_JPEG_A_success_nativeIDB_OS_hash_during_continuous_long");}const claims=storedPhotoClaims(lastNative,owner);if(claims.length===3&&secured===null){secured=claims;securedAt=performance.now()-elapsedStart;assert.ok(securedAt<1000000);await write("three-assets-before-offline.json",{owner,claims,elapsedMs:securedAt});}}
      await delay(1000);
    }
    assert.ok(firstJpeg);assert.ok(secured&&secured.length===3&&securedAt<1000000,"three_real_successful_photo_ACKs_required_within_the_actual_capture_budget_no_extra_wait");
    let state=lastNative;const fullQuarter=planOutbox(state,mainPlanId).find(row=>Date.parse(row.value.submission.batch.window.end)-Date.parse(row.value.submission.batch.window.start)===900000);assert.ok(fullQuarter);
    assert.equal(fullQuarter.value.submission.batch.candidates.length,3);for(const claim of secured)assert.ok(fullQuarter.value.submission.batch.candidates.some(c=>c.evidenceId===claim.ack.evidenceId&&c.contentHash===claim.ack.contentHash));
    quarterWitness=assertClosedQuarter(fullQuarter,planDetails(state,mainPlanId),fixture.model,contract);const tailLabel=await capture.locator(".capture-pill").innerText();activeTrace.push({elapsedMs:performance.now()-elapsedStart,label:tailLabel,finalBeforeOffline:true});assert.equal(tailLabel,"촬영 중");const actualNow=await student.evaluate(()=>Date.now());assert.ok(actualNow<Date.parse(captureProfile.validUntil)&&actualNow<Date.parse(stream.validUntil)&&actualNow<Date.parse(activeConnection.checkedAt)+(Date.parse(activeConnection.expiresAt)-Date.parse(activeConnection.checkedAt))/2&&actualNow<Date.parse(fixture.firstCutoff));await write("closed-quarter-witness.json",{...quarterWitness,activeTrace,elapsedMs:performance.now()-elapsedStart,securedAt,photoClaims:secured});
    offline=true;await studentContext.setOffline(true);state=await finishPlan(capture,mainPlanId);
    frozenCore=freezeOutbox(planOutbox(state,mainPlanId),contract);assert.ok(frozenCore.some(row=>row.originalReceipt===null));for(const row of frozenCore.filter(r=>r.originalReceipt===null))heldBatchIds.add(row.batchId);
    const coreFiles=await compareFiles(state,mainPlanId),coreDetails=planDetails(state,mainPlanId),coreStop=localPlan(state,mainPlanId).stop;
    // Reconnect authority and protocol without creating a second main plan or a gap in its source history.
    capture=await resumeOnline(owner,restarted);const resumedProfile=await prepareCapture(capture);assert.notEqual(resumedProfile.clockSyncId,captureProfile.clockSyncId);await write("online-protocol-ready.json",preparedWireProof(owner,restarted,resumedProfile));
    expiryFrozen=foreignWitness.outbox;assert.ok(expiryFrozen.length>0&&expiryFrozen.every(row=>row.originalReceipt===null&&row.originalRecentReceipt===null));
    const restored=await snapshot(student);assert.deepEqual(planDetails(restored,mainPlanId),coreDetails);preserveForeign(restored);
    const ownedFiles=coreFiles,allDetails=coreDetails;
    preserveForeign(await snapshot(student));await write("capture-stopped.json",{owner,mainPlanId,quarterWitness,frozenCore,warmupFrozen:foreignAckWitness.outbox,expiryFrozen,captureProfile,resumedProfile,coreStop,detailCount:coreDetails.length,files:ownedFiles,lastLocalExpiry:Math.max(...allDetails.map(r=>r.expiresAt),...ownedFiles.map(r=>Date.parse(r.ref.localExpiresAt))),elapsedMs:performance.now()-elapsedStart,camera:await student.evaluate(()=>globalThis.__wi07SyntheticCamera)});
    await studentContext.close();studentContext=null;
    const first=await control("first-published.json"),firstDetail=await teacherAt(first,1);await firstDetail.getByRole("button",{name:"이 발행본 확인",exact:true}).click();await firstDetail.getByText(/내 확인 완료/).waitFor();await write("first-confirmed.json",{target:first.report.target,text:await firstDetail.innerText()});
    const reconnect=await control("reconnect.json");assert.ok(reconnect.serverNow>Date.parse(captureProfile.validUntil));for(const old of frozenCore.filter(row=>row.originalReceipt===null))heldBatchIds.delete(old.batchId);assert.ok(heldPlanIds.has(foreignWitness.planId));offline=false;await launchStudent(reconnect.serverNow,undefined,true);await loginRecoveryOwner("student",owner);
    state=await waitState(student,s=>frozenCore.length>0&&frozenCore.every(old=>outboxRows(s).some(row=>row.id===old.batchId&&hasCompleteIntervalAck(row,contract))),150000);
    const lost=await control("lost-summary-reply.json");assertFrozenRecovery(frozenCore,outboxRows(state),{firstCutoff:fixture.firstCutoff,secondCutoff:fixture.secondCutoff,profileValidUntil:captureProfile.validUntil,lost,requests},contract);
    assert.equal(await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls),0);preserveForeign(state);await write("recovered.json",{state,original:frozenCore,outbox:outboxRows(state),responses,requests});
    await regrantOriginalFolder(owner); // Real current permission_required -> original handle grant, not a port replacement.
    const second=await control("second-published.json");assert.equal(second.report.target.revision,2);for(const row of frozenCore.filter(r=>r.originalReceipt===null&&!frozenCore.some(next=>next.intervalId===r.intervalId&&next.revision>r.revision)))assert.ok(second.report.sourceManifest.selected.some(source=>source.batchId===row.batchId&&source.contentHash===row.contentHash));
    const secondDetail=await teacherAt(second,2),target=second.report.target;
    let photos;const photoDeadline=performance.now()+150000;do{photos=await jsonGet(teacher,contract.reportIntervalEvidenceListPath(target));assert.equal(photos.status,200);if(photos.body.refs.length===3)break;assert.ok(performance.now()<photoDeadline,"three_actual_successful_selected_assets_required");await delay(500);}while(photos.body.refs.length!==3);assert.ok(contract.validateReportIntervalEvidenceList(photos.body).ok);assert.deepEqual(photos.body.target,target);assert.equal(photos.body.refs.length,3);
    const selectedSource=second.report.sourceManifest.selected,sourceBodies=outboxRows(await snapshot(student)).map(row=>row.value.submission.batch);
    const eligible=sourceBodies.filter(batch=>selectedSource.some(source=>source.batchId===batch.batchId&&source.contentHash===sha(contract.canonicalStudyInterval(batch)))).flatMap(batch=>batch.candidates);
    const hashes=await assertReportPhotos(secondDetail,target,photos.body.refs,ownedFiles,eligible);
    await write("second-checked.json",{target,refs:photos.body.refs,imageHashes:hashes,exactOSCandidateAssetIntersection:true});await studentContext.close();studentContext=null;
    const expiryTime=await control("outbox-expiry.json");await launchStudent(expiryTime.serverNow,undefined,true);await loginRecoveryOwner("other",foreignWitness.outbox[0].owner);
    state=await waitState(student,s=>expiryFrozen.every(old=>outboxRows(s).some(row=>row.id===old.batchId&&row.value.state==="expired"&&row.value.batchReceipt===null)),90000);
    for(const old of frozenCore){const row=outboxRows(state).find(row=>row.id===old.batchId);assert.ok(row);assert.equal(contract.canonicalStudyInterval(row.value.submission),old.canonicalBody);assert.ok(hasCompleteIntervalAck(row,contract));if(old.originalReceipt)assert.deepEqual(row.value.batchReceipt,old.originalReceipt);if(old.originalRecentReceipt)assert.deepEqual(row.value.recentReceipt,old.originalRecentReceipt);}preserveForeign(state);
    assert.match(await student.getByRole("region",{name:"내 학습 사진",exact:true}).innerText(),/기한 종료 [1-9]/);const expiredOtherUi=await student.getByRole("region",{name:"내 학습 사진",exact:true}).innerText();assert.equal(await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls),0);await studentContext.close();studentContext=null;
    await launchStudent(expiryTime.serverNow,undefined,true);await loginRecoveryOwner("student",owner);state=await waitState(student,s=>frozenCore.every(old=>outboxRows(s).some(row=>row.id===old.batchId&&hasCompleteIntervalAck(row,contract))),90000);assert.equal(await student.evaluate(()=>globalThis.__wi07SyntheticCamera.calls),0);preserveForeign(state);await write("outbox-expiry-checked.json",{state,neverACK:expiryFrozen,expiredOtherUi,returnedMainWithoutCapture:true});await studentContext.close();studentContext=null;
    const retention=await control("expiry.json");await launchStudent(retention.serverNow,undefined,true);await loginRecoveryOwner("student",owner);
    await regrantOriginalFolder(owner,false);await student.getByRole("button",{name:"지난 사진 정리 다시 확인",exact:true}).click();
    state=await waitState(student,s=>detailRows(s).filter(row=>row.owner.accountId==="student").length===0,90000);preserveForeign(state);
    for(const file of ownedFiles)assert.equal(await access(resolve(fixture.approvedFolder,file.filename)).then(()=>true,()=>false),false);
    for(const file of [...foreignAckWitness.files,...foreignWitness.files]){const bytes=await readFile(resolve(fixture.approvedFolder,file.filename));assert.equal(sha(bytes),file.hash);}
    const retainedDetail=await teacherAt(retention,2);for(const ref of photos.body.refs)assert.equal((await binaryGet(teacher,contract.reportIntervalEvidenceAssetPath(target,ref))).status,410);
    await write("expiry-checked.json",{mainDetails:0,foreignPreserved:true,expiredServerGET410:true,refs:photos.body.refs,state,reportText:await retainedDetail.innerText()});checks.push("full_real_quarter_original_scope_firstlate_exact_report_three_photos_native_owner_expiry");
  }
  }
  result.status="pass";
} catch (error) {
  result.status = await exists("manual-abort.json") ? "interrupted" : "failed"; result.error = redact(error.stack); process.exitCode = 1;
  if(teacher&&!teacher.isClosed()){
    await write("failure-teacher-state.json",{events:teacherDiagnostics,dom:await teacher.evaluate(()=>({text:document.body.innerText,images:[...document.querySelectorAll('img[alt="선정된 관찰 근거 사진"]')].map(img=>({src:img.getAttribute("src"),complete:img.complete,width:img.naturalWidth,height:img.naturalHeight}))}))}).catch(()=>{});
    await teacher.screenshot({path:resolve(output,"failure-teacher.png"),fullPage:true}).catch(()=>{});await writeFile(resolve(output,"failure-teacher.html"),redact(await teacher.content())).catch(()=>{});
  }
  if(student&&!student.isClosed()){await write("failure-native-state.json",await snapshot(student)).catch(()=>{});await write("failure-camera-state.json",await student.evaluate(()=>globalThis.__wi07SyntheticCamera)).catch(()=>{});}
  if (student && !student.isClosed()) { await student.screenshot({ path: resolve(output, "failure.png"), fullPage: true }).catch(() => {}); await writeFile(resolve(output, "failure.html"), await student.content()).catch(() => {}); }
} finally {
  result.teacherDiagnostics=teacherDiagnostics;result.apiStatuses=apiStatuses;result.errors = errors; result.requests = requests; result.responses = responses;
  await write("browser-result.json", result);
  await studentContext?.close(); await teacherContext?.close(); await teacherBrowser?.close(); await server?.close();
  // Keep the own persistent profile and actual created files as inspectable proof. Product cleanup runs in full expiry phase.
  await mkdir(resolve(output, "cleanup"), { recursive: true }); await write("cleanup/result.json", { ownedContextsClosed: true, viteClosed: true, externalFilesDeletedByHarness: false, approvedFolder: fixture.approvedFolder, currentFiles: await readdir(fixture.approvedFolder), profileRelative: basename(profile) });
}
