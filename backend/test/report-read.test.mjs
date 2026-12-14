import test from "node:test";
import assert from "node:assert/strict";
import { createIdentityFixture, createSessionFixture, createServerAccessContext, createStudyReadFixtures } from "@runners-high/contracts";
import { readPublishedReport } from "../dist/reports/read.js";
import { runReportPublication } from "../dist/reports/publication.js";
import { createPublicationFixture, supplementAt, testEvidencePolicy } from "./support/report-memory.mjs";
const { structuredClone } = globalThis;
const now = "2026-11-03T14:00:00.000Z";
const request = { facilityId: "facility-a", serviceDate: "2026-11-03", studentId: null, revision: null };
function context(accountId = "teacher-account-a", change = () => {}, checkedAt = now) {
  const records = { directory: createIdentityFixture(), session: createSessionFixture(accountId) }; change(records);
  const result = createServerAccessContext(records, checkedAt); assert.equal(result.ok, true); return result.value;
}
function fixture() {
  const original = createStudyReadFixtures();
  const reports = original.reports.map((r) => ({ ...r, content: { templateVersion: r.templateVersion, summary: r.summary,
    findings: [], highlightedFindingIds: [], sentences: [], evidenceRefs: [], priority: "limited_observation" } }));
  const b = reports[1]; b.findings = [{ findingId: "hidden-finding", kind: "single_prolonged", episodeIds: ["hidden-episode"], text: "hidden student" }];
  b.facts.episodes = [{ episodeId: "hidden-episode", facilityId: "facility-a", studentId: "student-b", sessionId: "hidden-session",
    reason: "phone_interaction_observed", firstObservedAt: "2026-11-03T10:00:00.000Z", lastObservedAt: "2026-11-03T10:10:00.000Z",
    captureIds: ["hidden-photo-1", "hidden-photo-2"], maxObservedGapMs: 600000, policyVersion: "fixture-only", status: "candidate", evidenceRefs: [] }];
  const bundle = { facility: original.facility, reports, counts: { rosterStudents: 999, managementStudents: 999, limitedStudents: 999,
    processingFailedStudents: 999, byReason: { absence_observed: 999, phone_interaction_observed: 999, desk_resting_observed: 999 } },
    metadata: { publicationKind: "first", secretInternalManifest: "do-not-leak-policy" },
    evidenceSelections: reports.map((r) => ({ studentId: r.facts.studentId, reportId: r.reportId, revision: r.revision,
      status: "prepared", intentIds: [`${r.facts.studentId}-intent`], issues: [] })) };
  const calls = [];
  const repository = { async getLatest(...args) { calls.push(["latest", ...args]); return bundle; },
    async getRevision(...args) { calls.push(["revision", ...args]); return args[2] === 1 ? bundle : null; } };
  return { bundle, repository, calls };
}
const read = (f, auth = context(), query = request) => readPublishedReport(f.repository, { now: () => now }, auth, query);

test("teacher list filters reports, failed rows, evidence and totals to currently assigned students", async () => {
  const f = fixture(); const result = await read(f);
  assert.equal(result.status, "available"); assert.equal(result.report.scope, "assigned_students");
  assert.equal(result.report.counts.rosterStudents, 1); assert.equal(result.report.counts.managementStudents, 0);
  assert.equal(result.report.counts.limitedStudents, 1); assert.equal(result.report.counts.byReason.phone_interaction_observed, 0);
  assert.deepEqual(result.report.students.map((s) => s.studentId), ["student-a"]);
  assert.equal(result.report.reports.length, 1); assert.equal(result.report.evidenceSelections.length, 1);
  assert.doesNotMatch(JSON.stringify(result), /student-b|hidden-|999|do-not-leak-policy|teacherAccountIds/);
  f.bundle.facility.students[1] = { status: "failed", studentId: "student-b", reason: "processing_failed" };
  f.bundle.reports.pop(); f.bundle.evidenceSelections.pop();
  assert.equal((await read(f)).report.counts.processingFailedStudents, 0);
});

test("facility admin sees all students and unique per-reason counts recomputed from selected findings", async () => {
  const f = fixture(); const result = await read(f, context("admin-account-a"));
  assert.equal(result.status, "available"); assert.equal(result.report.scope, "facility");
  assert.equal(result.report.counts.rosterStudents, 2); assert.equal(result.report.counts.managementStudents, 1);
  assert.equal(result.report.counts.byReason.phone_interaction_observed, 1);
  const single = await read(f, context("admin-account-a"), { ...request, studentId: "student-a" });
  assert.equal(single.report.scope, "student"); assert.equal(single.report.counts.managementStudents, 0);
});

test("untrusted, stale, revoked, wrong-facility and unassigned access never reads repository", async () => {
  for (const auth of [{ role: "facility_admin" }, context("student-account-a"), context("teacher-account-b"),
    context("teacher-account-a", (r) => { r.session.revokedAt = now; }), context("teacher-account-a", () => {}, "2026-11-03T13:59:59.999Z")]) {
    const f = fixture(); assert.equal((await read(f, auth)).status, "forbidden"); assert.equal(f.calls.length, 0);
  }
  const f = fixture(); assert.equal((await read(f, context(), { ...request, studentId: "student-b" })).status, "forbidden"); assert.equal(f.calls.length, 0);
});

test("specific revision is read exactly and never silently replaced by the latest", async () => {
  const f = fixture(); assert.equal((await read(f, context(), { ...request, revision: 1 })).status, "available");
  assert.equal((await read(f, context(), { ...request, revision: 2 })).status, "not_found");
  assert.deepEqual(f.calls.map((c) => c[0]), ["revision", "revision"]);
  f.repository.getRevision = async () => ({ ...f.bundle, facility: { ...f.bundle.facility, revision: 2 } });
  assert.equal((await read(f, context(), { ...request, revision: 1 })).reason, "invalid_stored_report");
});

test("repository cannot mix a different facility, student report identity or incomplete atomic manifest", async () => {
  for (const corrupt of [
    (b) => { b.facility.roster.period.facilityId = "facility-b"; },
    (b) => { b.reports[0].reportId = "wrong-report-id"; },
    (b) => { b.reports.pop(); },
    (b) => { b.facility.students.push(b.facility.students[0]); },
    (b) => { b.evidenceSelections[0].studentId = "student-c"; },
  ]) {
    const f = fixture(); corrupt(f.bundle);
    assert.equal((await read(f)).reason, "invalid_stored_report");
  }
});

test("view is detached and a revoked assignment takes effect on a freshly loaded request", async () => {
  const f = fixture(); const before = structuredClone(f.bundle);
  const result = await read(f); result.report.reports[0].summary = "client edit"; result.report.students.pop();
  assert.deepEqual(f.bundle, before);
  const revoked = context("teacher-account-a", (r) => { r.directory.teacherAssignments[0].validUntil = now; });
  const empty = await read(f, revoked); assert.equal(empty.status, "available"); assert.equal(empty.report.counts.rosterStudents, 0);
  assert.equal(empty.report.evidenceSelections.length, 0); assert.equal(empty.report.reports.length, 0);
});

test("invalid queries and dependency failures remain explicit", async () => {
  for (const query of [{ ...request, serviceDate: "2026-02-30" }, { ...request, revision: 0 }, { ...request, injectedRole: "admin" }]) {
    const f = fixture(); assert.equal((await read(f, context(), query)).status, "invalid_request"); assert.equal(f.calls.length, 0);
  }
  const f = fixture(); f.repository.getLatest = async () => { throw new Error("private database detail"); };
  assert.deepEqual(await read(f), { status: "retryable_error", reason: "dependency_failure" });
});

test("real aggregation, rendering, publication and scoped reads retain both immutable revisions", async () => {
  const f = createPublicationFixture();
  f.input.captures[2].receivedAt = now;
  f.input.observations[2].captureReceivedAt = now;
  f.input.observations[2].revision.receivedAt = now;
  const first = await runReportPublication(f.ports, f.request("first_22", testEvidencePolicy));
  assert.equal(first.status, "published");
  const view = (query = request, accountId = "teacher-account-a") => readPublishedReport(
    f.repository, f.ports.clock, context(accountId, () => {}, f.now), query,
  );
  const teacherFirst = await view();
  assert.equal(teacherFirst.status, "available");
  assert.equal(teacherFirst.report.reports.length, 1);
  assert.equal(teacherFirst.report.reports[0].facts.metrics.person_visible.denominator, 4);
  assert.doesNotMatch(JSON.stringify(teacherFirst), /student-b|teacherAccountIds/);
  assert.equal((await view(request, "admin-account-a")).report.counts.rosterStudents, 2);
  f.now = supplementAt;
  const second = await runReportPublication(f.ports, f.request("supplement_02", testEvidencePolicy));
  assert.equal(second.status, "published");
  const latest = await view();
  assert.equal(latest.report.revision, 2);
  assert.equal(latest.report.reports[0].facts.metrics.person_visible.denominator, 5);
  assert.deepEqual((await view({ ...request, revision: 1 })).report, teacherFirst.report);
  assert.deepEqual(latest.report.reports[0].supersedes, {
    reportId: teacherFirst.report.reports[0].reportId, revision: 1,
  });
});

test("failed atomic publication exposes no partial read; successful retry exposes the complete manifest", async () => {
  const f = createPublicationFixture(); f.repository.failAfterWrites = 2;
  assert.equal((await runReportPublication(f.ports, f.request())).status, "retryable_error");
  const view = () => readPublishedReport(f.repository, f.ports.clock,
    context("admin-account-a", () => {}, f.now), request);
  assert.deepEqual(await view(), { status: "not_found" });
  f.repository.failAfterWrites = null;
  assert.equal((await runReportPublication(f.ports, f.request())).status, "published");
  const result = await view();
  assert.equal(result.status, "available");
  assert.equal(result.report.students.length, 2); assert.equal(result.report.reports.length, 2);
  assert.equal(result.report.counts.processingFailedStudents, 0);
});

test("stored report sentences resolve their numerical and finding sources after publication and reload", async () => {
  const resolve = (root, path) => {
    let value = root;
    for (const part of path.match(/(?:[^.[\]]+|\[[^\]]*\])/g) ?? []) {
      if (part.startsWith("[")) {
        const match = part.match(/^\[([^=]+)=(.*)\]$/);
        if (!match || !Array.isArray(value)) return undefined;
        value = value.find((row) => row[match[1]] === JSON.parse(match[2]));
      } else value = value?.[part];
    }
    return value;
  };
  for (const states of [Array(5).fill("yes"), Array(21).fill("no"), ["unknown"], ["missing"]]) {
    const f = createPublicationFixture(states);
    assert.equal((await runReportPublication(f.ports, f.request())).status, "published");
    const storedBefore = await f.repository.getRevision("facility-a", "2026-11-03", 1);
    f.input.captures.length = 0; f.input.observations.length = 0;
    const result = await readPublishedReport(f.repository, f.ports.clock,
      context("admin-account-a", () => {}, f.now), { ...request, revision: 1 });
    assert.equal(result.status, "available");
    for (const report of result.report.reports) {
      for (const sentence of report.content.sentences) for (const path of sentence.factPaths) {
        assert.notEqual(resolve(report, path), undefined, `${sentence.kind}: ${path}`);
      }
      const sources = report.content.supportingFacts;
      assert.equal(sources.periodMinutes, 10);
      assert.equal(sources.absenceRatio.numerator + report.facts.metrics.person_visible.numerator,
        report.facts.metrics.person_visible.denominator);
      for (const period of sources.periodMetrics) {
        assert(period.start >= report.facts.period.start && period.end <= report.facts.period.end);
      }
    }
    result.report.reports[0].content.supportingFacts.counts.capturesReceived = 999;
    assert.deepEqual(await f.repository.getRevision("facility-a", "2026-11-03", 1), storedBefore);
  }
});
