import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate as nextTurn } from "node:timers/promises";
import { bindObservationEvidenceSource } from "./evidence-source.ts";
import { TeacherObservationsController } from "./controller.ts";
import { SelectedIntervalEvidenceController } from "../interval-evidence-read/controller.ts";
import { createTeacherIntervalEvidenceSource } from "../interval-evidence-read/transport.ts";

const { Response, TextEncoder, TextDecoder, Uint8Array, crypto, AbortController } = globalThis;
const base = Date.parse("2026-11-18T03:00:00.000Z");
const target = { facilityId: "facility", serviceDate: "2026-11-18", studentId: "student-a" };
const bytes = new TextEncoder().encode("synthetic test image bytes");
const hash = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)),
  n => n.toString(16).padStart(2, "0")).join("");
const ref = { assetId: "asset-a", evidenceId: "evidence-a", contentHash: hash,
  capturedAt: new Date(base - 1_000).toISOString(), expiresAt: new Date(base + 10_000).toISOString() };
const headers = { "Cache-Control": "private, no-store", "X-Content-Type-Options": "nosniff",
  "Cross-Origin-Resource-Policy": "same-origin", "X-RHV-Directory-Version": "directory-v7" };
const flush = () => nextTurn();

async function fixture() {
  let elapsed = 0, token = 0, version = "directory-v7", reader = "account/session-v1", available = true, refs = [ref];
  const calls = [], created = [], revoked = [], timers = new Map();
  const observations = new TeacherObservationsController({
    async readPage() { return { status: "available", scope: "assigned_students", period: target,
      directoryVersion: "directory-v7", page: { after: null, nextAfter: null, limit: 25 },
      students: [{ studentId: target.studentId, displayName: "합성 학생", status: "active" }] }; },
    async readStudent() { return { status: "available", scope: "student", period: target,
      directoryVersion: "directory-v7", student: { studentId: target.studentId } }; },
  });
  await observations.openDay(target); await observations.openStudent(target.studentId);
  const source = createTeacherIntervalEvidenceSource({
    currentCaller: () => reader,
    now: () => base + elapsed,
    monotonicNow: () => elapsed,
    async fetcher(url, init) {
      calls.push({ url, init });
      if (!available) return new Response(null, { status: 404 });
      if (url.includes("/assets/")) return new Response(bytes, {
        headers: { ...headers, "X-RHV-Directory-Version": version, "Content-Type": "image/jpeg" },
      });
      return new Response(JSON.stringify({ schemaVersion: 1, status: "available", target,
        directoryVersion: version, refs }), {
        headers: { ...headers, "X-RHV-Directory-Version": version, "Content-Type": "application/json" },
      });
    },
  });
  const ports = {
    now: () => base + elapsed, monotonicNow: () => elapsed,
    set(callback, delay) { const id = ++token; timers.set(id, { at: elapsed + delay, callback }); return id; },
    clear(id) { timers.delete(id); },
    createURL(blob) { const url = "blob:observation-" + created.length; created.push({ url, blob }); return url; },
    revokeURL(url) { revoked.push(url); },
  };
  const bound = bindObservationEvidenceSource(source, "directory-v7");
  const photos = new SelectedIntervalEvidenceController(bound, () => observations.denyPhoto(target), ports);
  async function advance(milliseconds) {
    const end = elapsed + milliseconds;
    for (;;) {
      const due = [...timers].filter(([, timer]) => timer.at <= end).sort((a, b) => a[1].at - b[1].at)[0];
      if (!due) break;
      elapsed = due[1].at; timers.delete(due[0]); due[1].callback(); await flush();
    }
    elapsed = end; await flush();
  }
  return { observations, source, bound, photos, created, revoked, calls, timers, advance,
    setVersion(value) { version = value; }, setCaller(value) { reader = value; },
    setAvailable(value) { available = value; }, setRefs(value) { refs = value; } };
}

test("current observation target uses the shared pre-report path and image proof before a URL is created", async () => {
  const f = await fixture();
  try {
    await f.photos.open(target, "account/session-v1");
    assert.equal(f.photos.snapshot().images[0].status, "ready");
    assert.equal(f.created.length, 1);
    assert.equal(await f.created[0].blob.text(), new TextDecoder().decode(bytes));
    assert.deepEqual(f.calls.map(call => call.url), [
      "/api/interval-evidence/facility/2026-11-18/students/student-a",
      "/api/interval-evidence/facility/2026-11-18/students/student-a/assets/asset-a?evidenceId=evidence-a&contentHash=" + hash,
    ]);
    assert.equal(f.calls[1].init.credentials, "same-origin");
    assert.equal(f.calls[1].init.cache, "no-store");
    assert.equal(f.observations.snapshot().detail.status, "ready");
  } finally { f.photos.close(); }
  assert.deepEqual(f.revoked, ["blob:observation-0"]);
  assert.equal(f.timers.size, 0);
});

test("a photo list for a newer directory version clears old observation detail before downloading", async () => {
  const f = await fixture(); f.setVersion("directory-v8");
  try {
    await f.photos.open(target, "account/session-v1");
    assert.equal(f.photos.snapshot().status, "scope_changed");
    assert.equal(f.calls.length, 1);
    assert.equal(f.created.length, 0);
    assert.equal(f.observations.snapshot().page.status, "forbidden");
    assert.equal(f.observations.snapshot().detail.status, "idle");
  } finally { f.photos.close(); }
});

test("an incompatible expected directory proof never reaches the shared asset reader", async () => {
  const f = await fixture();
  const result = await f.bound.read(target, ref, "directory-v8", new AbortController().signal);
  assert.equal(result.status, "scope_changed");
  assert.equal(f.calls.length, 0);
});

test("five-second permission revalidation revokes owned URLs and removes the matching observation detail", async () => {
  const f = await fixture();
  try {
    await f.photos.open(target, "account/session-v1");
    f.setVersion("directory-v8"); await f.advance(5_000);
    assert.equal(f.photos.snapshot().status, "scope_changed");
    assert.deepEqual(f.revoked, ["blob:observation-0"]);
    assert.equal(f.observations.snapshot().detail.status, "idle");
    assert.equal(f.timers.size, 0);
  } finally { f.photos.close(); }
});

test("an honest empty list or unavailable original keeps received statistics visible", async () => {
  for (const unavailable of [false, true]) {
    const f = await fixture(); f.setRefs([]); f.setAvailable(!unavailable);
    try {
      await f.photos.open(target, "account/session-v1");
      assert.equal(f.photos.snapshot().status, unavailable ? "unavailable" : "empty");
      assert.equal(f.observations.snapshot().detail.status, "ready");
      assert.equal(f.created.length, 0);
      assert.equal(f.calls.length, 1);
    } finally { f.photos.close(); }
  }
});

test("the shared server TTL revokes the image while observation detail stays readable", async () => {
  const f = await fixture();
  try {
    await f.photos.open(target, "account/session-v1"); await f.advance(10_000);
    assert.equal(f.photos.snapshot().images[0].status, "expired");
    assert.deepEqual(f.revoked, ["blob:observation-0"]);
    assert.equal(f.observations.snapshot().detail.status, "ready");
  } finally { f.photos.close(); }
});

test("caller-generation changes fail closed through the shared source", async () => {
  const f = await fixture(); f.setCaller(null);
  try {
    await f.photos.open(target, "account/session-v1");
    assert.equal(f.photos.snapshot().status, "forbidden");
    assert.equal(f.calls.length, 0);
    assert.equal(f.observations.snapshot().detail.status, "idle");
  } finally { f.photos.close(); }
});
