import assert from "node:assert/strict";
import test from "node:test";
import { createTeacherReportSource } from "./transport.ts";

test("identical selected photo IDs use the content hash of the exact report revision", async () => {
  const first = "a".repeat(64), second = "b".repeat(64);
  const target = { facilityId: "facility", serviceDate: "2026-11-16", studentId: "student", reportId: "report", revision: 2 };
  const base = "/api/reports/facility/2026-11-16/students/student/report/revisions/2/evidence/photo";
  const payloads = new Map([[`${base}/${first}`, "first-file"], [`${base}/${second}`, "second-file"]]);
  const source = createTeacherReportSource(async (url, { credentials, cache }) => {
    assert.equal(credentials, "same-origin");
    assert.equal(cache, "no-store");
    return payloads.has(url) ? new globalThis.Response(payloads.get(url), { headers: { "Content-Type": "image/jpeg" } })
      : new globalThis.Response(null, { status: 404 });
  });
  const signal = new globalThis.AbortController().signal;
  for (const [contentHash, expected] of [[first, "first-file"], [second, "second-file"]]) {
    const response = await source.readEvidence(target, { evidenceId: "photo", contentHash, status: "available" }, signal);
    assert.equal(response.status, "available");
    assert.equal(await response.blob.text(), expected);
  }
});

test("only a latest day report exposes a confirmed unavailable roster", async () => {
  const target = { facilityId: "facility", serviceDate: "2026-11-16" };
  const source = createTeacherReportSource(async (url) => url.endsWith("2026-11-17")
    ? new globalThis.Response(null, { status: 404 })
    : new globalThis.Response(JSON.stringify({ status: "roster_unavailable" }),
      { headers: { "Content-Type": "application/json" } }));
  const signal = new globalThis.AbortController().signal;
  assert.deepEqual(await source.readDay(target, signal), { status: "roster_unavailable" });
  assert.deepEqual(await source.readDay({ ...target, serviceDate: "2026-11-17" }, signal), { status: "not_found" });
  assert.deepEqual(await source.readDay({ ...target, revision: 1 }, signal), { status: "retryable_error" });
  assert.deepEqual(await source.readStudent({ ...target, studentId: "student", reportId: "report", revision: 1 }, signal),
    { status: "retryable_error" });
});
