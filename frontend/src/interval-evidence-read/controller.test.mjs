import test from "node:test";
import assert from "node:assert/strict";
import { SelectedIntervalEvidenceController } from "./controller.ts";
const { Blob, structuredClone } = globalThis;
const base = Date.parse("2026-11-18T01:00:00.000Z"), at = ms => new Date(base + ms).toISOString();
const target = { facilityId: "facility", serviceDate: "2026-11-18", studentId: "student", facilityRevision: 2, reportId: "report", revision: 3 };
const ref = { assetId: "asset", evidenceId: "evidence", contentHash: "a".repeat(64), capturedAt: at(-1_000), expiresAt: at(10_000) };
const threeRefs = [ref, { ...ref, assetId: "asset-2", evidenceId: "evidence-2" }, { ...ref, assetId: "asset-3", evidenceId: "evidence-3" }];
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r; }); return { promise, resolve }; };
const flush = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };
function fixture() {
  let now = base, wallOffset = 0, id = 0, denied = 0, listCalls = 0; const timers = new Map(), created = [], revoked = [], reads = [], hooks = {};
  const ports = { now: () => now + wallOffset, monotonicNow: () => now - base, set(callback, delay) { const token = ++id; timers.set(token, { at: now + delay, callback }); return token; }, clear(token) { timers.delete(token); },
    createURL(blob) { const url = "blob:fixture-" + (created.length + 1); created.push({ url, blob }); return url; }, revokeURL(url) { revoked.push(url); } };
  const source = { async list(t, signal) { listCalls++; return hooks.list ? hooks.list(t, signal) : { status: "available", target: structuredClone(t), directoryVersion: "directory-v2", refs: [ref] }; },
    async read(t, r, version, signal) { reads.push({ target: structuredClone(t), ref: r, version, signal }); return hooks.read ? hooks.read(t, r, version, signal) : { status: "available", blob: new Blob([t.studentId]) }; }, cancelPending() {} };
  const controller = new SelectedIntervalEvidenceController(source, () => { denied++; }, ports);
  async function advance(ms) {
    const end = now + ms;
    for (;;) { const due = [...timers].filter(([,t]) => t.at <= end).sort((a,b) => a[1].at-b[1].at)[0]; if (!due) break; now = due[1].at; timers.delete(due[0]); due[1].callback(); await flush(); }
    now = end; await flush();
  }
  return { controller, hooks, source, ports, created, revoked, reads, timers, advance, shiftWall(ms) { wallOffset = ms; }, get denied() { return denied; }, get listCalls() { return listCalls; } };
}
test("component lifecycle releases object URLs, requests and timers when a target/account generation changes or unmounts", async () => {
  const f = fixture(); await f.controller.open(target, "account-1"); assert.equal(f.controller.snapshot().images[0].status, "ready");
  assert.equal(f.reads[0].version, "directory-v2"); assert.equal(f.timers.size, 2);
  await f.controller.open({ ...target, studentId: "student-2" }, "account-1"); assert.deepEqual(f.revoked, ["blob:fixture-1"]); assert.equal(f.reads[0].signal.aborted, true);
  await f.controller.open({ ...target, studentId: "student-2" }, "account-2"); assert.deepEqual(f.revoked, ["blob:fixture-1", "blob:fixture-2"]);
  f.controller.close(); assert.deepEqual(f.revoked, ["blob:fixture-1", "blob:fixture-2", "blob:fixture-3"]); assert.equal(f.timers.size, 0); assert.equal(f.controller.snapshot().images.length, 0);
});
test("a late read from the previous student cannot create an object URL or overwrite the replacement student", async () => {
  const f = fixture(), gate = deferred(); f.hooks.read = async t => t.studentId === "student" ? gate.promise : { status: "available", blob: new Blob(["replacement"]) };
  const old = f.controller.open(target, "account-1"); await flush();
  await f.controller.open({ ...target, studentId: "student-2", revision: 4, facilityRevision: 5 }, "account-1"); assert.equal(f.reads[0].signal.aborted, true);
  gate.resolve({ status: "available", blob: new Blob(["old"]) }); await old;
  assert.equal(f.created.length, 1); assert.equal(await f.created[0].blob.text(), "replacement"); assert.equal(f.controller.snapshot().images[0].url, "blob:fixture-1"); f.controller.close();
});
test("periodic permission rejection clears every photo and notifies the parent to discard report statistics/detail", async () => {
  const f = fixture(); f.hooks.list = async t => f.listCalls > 1 ? { status: "forbidden" } : { status: "available", target: t, directoryVersion: "directory-v2", refs: [ref, { ...ref, assetId: "asset-2", evidenceId: "evidence-2" }] };
  await f.controller.open(target, "account"); assert.equal(f.created.length, 2); await f.advance(5_000);
  assert.equal(f.denied, 1); assert.deepEqual(f.revoked, ["blob:fixture-1", "blob:fixture-2"]); assert.equal(f.controller.snapshot().status, "forbidden"); assert.equal(f.controller.snapshot().images.length, 0); assert.equal(f.timers.size, 0);
});
test("a changed directory proof invalidates old selection authorization even when the same report and refs remain", async () => {
  const f = fixture(); f.hooks.list = async t => ({ status: "available", target: t, directoryVersion: f.listCalls > 1 ? "directory-v3" : "directory-v2", refs: [ref] });
  await f.controller.open(target, "account"); await f.advance(5_000);
  assert.equal(f.denied, 1); assert.equal(f.controller.snapshot().status, "scope_changed"); assert.deepEqual(f.revoked, ["blob:fixture-1"]);
});
test("permission revocation while an abort-ignoring image is pending aborts the request and ignores its eventual bytes", async () => {
  const f = fixture(), gate = deferred(); f.hooks.read = () => gate.promise;
  f.hooks.list = async t => f.listCalls > 1 ? { status: "forbidden" } : { status: "available", target: t, directoryVersion: "directory-v2", refs: threeRefs };
  const pending = f.controller.open(target, "account"); await flush(); await f.advance(5_000);
  assert.equal(f.denied, 1); assert.equal(f.reads[0].signal.aborted, true); gate.resolve({ status: "available", blob: new Blob(["late"]) }); await pending;
  assert.equal(f.reads.length, 1); assert.equal(f.created.length, 0); assert.equal(f.controller.snapshot().status, "forbidden");
});
test("each photo expires at its first server TTL, aborts pending work and never displays late valid bytes", async () => {
  const f = fixture(), gate = deferred(); f.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: [ref, { ...ref, assetId: "asset-2", evidenceId: "evidence-2", expiresAt: at(20_000) }] });
  f.hooks.read = async (_t, r) => r.assetId === "asset" ? gate.promise : { status: "available", blob: new Blob(["longer-lived"]) };
  const pending = f.controller.open(target, "account"); await flush(); await f.advance(10_000);
  assert.equal(f.reads[0].signal.aborted, true); assert.deepEqual(f.controller.snapshot().images.map(v => v.status), ["expired", "loading"]);
  gate.resolve({ status: "available", blob: new Blob(["expired"]) }); await pending; assert.equal(f.created.length, 1);
  assert.deepEqual(f.controller.snapshot().images.map(v => v.status), ["expired", "ready"]);
  await f.advance(10_000); assert.deepEqual(f.revoked, ["blob:fixture-1"]); assert.ok(f.controller.snapshot().images.every(v => v.status === "expired")); f.controller.close();
});
test("a metadata refresh cannot extend the original TTL or download the same expired asset again", async () => {
  const f = fixture(); f.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: [{ ...ref, expiresAt: f.listCalls > 1 ? at(50_000) : ref.expiresAt }] });
  await f.controller.open(target, "account"); await f.advance(10_000);
  assert.equal(f.reads.length, 1); assert.equal(f.controller.snapshot().images[0].status, "expired"); assert.equal(f.controller.snapshot().images[0].ref.expiresAt, at(10_000)); assert.deepEqual(f.revoked, ["blob:fixture-1"]); f.controller.close();
});
test("an honest empty server list can acquire a later exact selection without inventing a placeholder photo", async () => {
  const f = fixture(); f.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: f.listCalls === 1 ? [] : [ref] });
  await f.controller.open(target, "account"); assert.equal(f.controller.snapshot().status, "empty"); assert.equal(f.created.length, 0);
  await f.advance(5_000); assert.equal(f.controller.snapshot().images[0].status, "ready"); assert.equal(f.created.length, 1); f.controller.close();
});
test("unavailable/hash failure is separate from report permission; image decode failure revokes only its owned URL", async () => {
  const f = fixture(); f.hooks.read = async () => ({ status: "unavailable" }); await f.controller.open(target, "account");
  assert.equal(f.controller.snapshot().images[0].status, "unavailable"); assert.equal(f.denied, 0);
  delete f.hooks.read; await f.controller.open(target, "account"); f.controller.imageFailed(ref, f.controller.snapshot().images[0].url);
  assert.equal(f.controller.snapshot().images[0].status, "unavailable"); assert.deepEqual(f.revoked, ["blob:fixture-1"]); f.controller.close(); assert.equal(f.revoked.length, 1);
});
test("failed access revalidation clears cached photos, while foreign metadata and duplicate refs never start a binary read", async () => {
  const f = fixture(); f.hooks.list = async t => f.listCalls > 1 ? { status: "retryable_error" } : { status: "available", target: t, directoryVersion: "directory-v2", refs: [ref] };
  await f.controller.open(target, "account"); await f.advance(5_000); assert.equal(f.controller.snapshot().status, "retryable_error"); assert.equal(f.controller.snapshot().images.length, 0); assert.equal(f.denied, 0); assert.deepEqual(f.revoked, ["blob:fixture-1"]);
  const g = fixture(); g.hooks.list = async t => ({ status: "available", target: { ...t, studentId: "foreign" }, directoryVersion: "directory-v2", refs: [ref] });
  await g.controller.open(target, "account"); assert.equal(g.reads.length, 0); assert.equal(g.controller.snapshot().status, "retryable_error");
  g.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: [ref, ref] });
  await g.controller.open(target, "account"); assert.equal(g.reads.length, 0); assert.equal(g.controller.snapshot().status, "retryable_error");
});

test("late metadata after unmount cannot start reads, timers or URLs, and a changed capture timestamp cannot reset first TTL", async () => {
  const f = fixture(), gate = deferred(); f.hooks.list = () => gate.promise;
  const pending = f.controller.open(target, "account"); f.controller.close(); gate.resolve({ status: "available", target, directoryVersion: "directory-v2", refs: [ref] }); await pending;
  assert.equal(f.reads.length, 0); assert.equal(f.created.length, 0); assert.equal(f.timers.size, 0); assert.equal(f.controller.snapshot().status, "idle");
  const g = fixture(); g.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: [{ ...ref, capturedAt: g.listCalls > 1 ? at(-500) : ref.capturedAt, expiresAt: g.listCalls > 1 ? at(50_000) : ref.expiresAt }] });
  await g.controller.open(target, "account"); await g.advance(5_000); assert.equal(g.controller.snapshot().status, "retryable_error"); assert.deepEqual(g.revoked, ["blob:fixture-1"]); assert.equal(g.reads.length, 1);
});
test("a directory change on the binary response denies the parent without ever creating a photo URL", async () => {
  const f = fixture(); f.hooks.read = async () => ({ status: "scope_changed" }); await f.controller.open(target, "account");
  assert.equal(f.controller.snapshot().status, "scope_changed"); assert.equal(f.denied, 1); assert.equal(f.created.length, 0); assert.equal(f.timers.size, 0);
});

test("moving the wall clock backwards cannot extend a displayed photo beyond its original monotonic TTL", async () => {
  const f = fixture(); await f.controller.open(target, "account"); f.shiftWall(-60_000); await f.advance(10_000);
  assert.equal(f.controller.snapshot().images[0].status, "expired"); assert.deepEqual(f.revoked, ["blob:fixture-1"]); assert.equal(f.reads.length, 1); f.controller.close();
});

test("an old image error cannot revoke a replacement URL for the same physical ref after changing report target", async () => {
  const f = fixture(); await f.controller.open(target, "account"); const old = f.controller.snapshot().images[0].url;
  await f.controller.open({ ...target, revision: 4, facilityRevision: 3 }, "account"); const current = f.controller.snapshot().images[0].url;
  f.controller.imageFailed(ref, old); assert.equal(f.controller.snapshot().images[0].url, current); assert.deepEqual(f.revoked, [old]); f.controller.close();
});

test("three selected photos all load through a capacity-one image source without concurrent reads", async () => {
  const f = fixture(), gates = threeRefs.map(deferred); let active = 0, maxActive = 0;
  f.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: threeRefs });
  f.hooks.read = async (_t, r) => {
    active++; maxActive = Math.max(maxActive, active);
    try {
      if (active > 1) return { status: "retryable_error" };
      return await gates[threeRefs.findIndex(item => item.assetId === r.assetId)].promise;
    } finally { active--; }
  };
  const pending = f.controller.open(target, "account"); await flush(); assert.equal(f.reads.length, 1);
  for (let i = 0; i < gates.length; i++) {
    gates[i].resolve({ status: "available", blob: new Blob([threeRefs[i].assetId]) }); await flush();
    assert.equal(f.reads.length, Math.min(i + 2, 3));
  }
  await pending; assert.equal(maxActive, 1); assert.ok(f.controller.snapshot().images.every(image => image.status === "ready"));
  assert.equal(f.created.length, 3); f.controller.close(); assert.deepEqual(f.revoked, f.created.map(item => item.url));
});

for (const change of ["close", "target", "caller"]) test(`queued photos from an old reader never start after ${change}`, async () => {
  const f = fixture(), gate = deferred(); let calls = 0;
  f.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: threeRefs });
  f.hooks.read = async () => ++calls === 2 ? gate.promise : { status: "available", blob: new Blob(["current"]) };
  const pending = f.controller.open(target, "account"); await flush();
  assert.equal(f.reads.length, 2); assert.equal(f.created.length, 1);
  if (change === "close") f.controller.close();
  else await f.controller.open(change === "target" ? { ...target, studentId: "replacement" } : target, change === "caller" ? "replacement-account" : "account");
  const count = f.reads.length, snapshot = f.controller.snapshot(); assert.equal(f.reads[1].signal.aborted, true);
  assert.ok(f.revoked.includes("blob:fixture-1"));
  gate.resolve({ status: "available", blob: new Blob(["old"]) }); await pending;
  assert.equal(f.reads.length, count); assert.equal(count, change === "close" ? 2 : 5); assert.equal(f.controller.snapshot(), snapshot);
  assert.equal(f.created.length, change === "close" ? 1 : 4); f.controller.close();
});

test("a queued photo's TTL is checked immediately before its read and does not block later live photos", async () => {
  const f = fixture(), gate = deferred(), queued = [ref, { ...threeRefs[1], expiresAt: at(1_000) }, threeRefs[2]];
  f.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: queued });
  f.hooks.read = async (_t, r) => r.assetId === ref.assetId ? gate.promise : { status: "available", blob: new Blob([r.assetId]) };
  const pending = f.controller.open(target, "account"); await flush(); assert.equal(f.reads.length, 1);
  // Move the wall clock without firing the expiry timer: the queue must independently recheck TTL.
  f.shiftWall(1_000); gate.resolve({ status: "available", blob: new Blob(["first"]) }); await pending;
  assert.deepEqual(f.reads.map(read => read.ref.assetId), [ref.assetId, threeRefs[2].assetId]);
  assert.deepEqual(f.controller.snapshot().images.map(image => image.status), ["ready", "expired", "ready"]); f.controller.close();
});

test("permission rejection of the active photo denies the reader before any queued photo is requested", async () => {
  const f = fixture(); f.hooks.list = async t => ({ status: "available", target: t, directoryVersion: "directory-v2", refs: threeRefs });
  f.hooks.read = async () => ({ status: "forbidden" }); await f.controller.open(target, "account");
  assert.equal(f.reads.length, 1); assert.equal(f.denied, 1); assert.equal(f.controller.snapshot().status, "forbidden");
  assert.equal(f.created.length, 0); assert.equal(f.timers.size, 0);
});
