import test from "node:test";
import assert from "node:assert/strict";
import { createUnavailableRosterFixture } from "@runners-high/contracts";
import { runReportPublication, dispatchPendingReportEvidence } from "../dist/reports/publication.js";
import { createPublicationFixture, firstAt, supplementAt, testEvidencePolicy } from "./support/report-memory.mjs";
import { at } from "./support/aggregation-fixtures.mjs";
const { structuredClone } = globalThis;
const publish = (fixture, slot = "first_22", evidencePolicy = null) => runReportPublication(fixture.ports, fixture.request(slot, evidencePolicy));
const lateAt = "2026-11-03T14:00:00.000Z";

function delayObservation(fixture, index = 2) {
  fixture.input.captures[index].receivedAt = lateAt;
  fixture.input.observations[index].captureReceivedAt = lateAt;
  fixture.input.observations[index].revision.receivedAt = "2026-11-03T14:00:01.000Z";
}
function addNonanalysis(fixture) {
  const capture = structuredClone(fixture.input.captures[0]);
  Object.assign(capture.submission, { captureId: "general-extra", captureSequence: 99, capturedAt: at(0.5),
    capturePurpose: "general", analysisEligibility: "ineligible", analysisSlotId: null });
  capture.receivedAt = lateAt;
  const observation = structuredClone(fixture.input.observations[0]);
  Object.assign(observation.revision.submission, { captureId: "general-extra", observationId: "general-extra-o" });
  observation.revision.submission.focus.captureId = "general-extra";
  observation.captureReceivedAt = lateAt; observation.revision.receivedAt = lateAt;
  fixture.input.captures.push(capture); fixture.input.observations.push(observation);
}

test("first publication atomically preserves full roster, student facts, exact policy and immutable report targets", async () => {
  const fixture = createPublicationFixture(); const result = await publish(fixture);
  assert.equal(result.status, "published");
  const { bundle } = result;
  assert.equal(bundle.facility.publicationSlot, "first_22"); assert.equal(bundle.metadata.publicationKind, "first");
  assert.equal(bundle.facility.dataCutoff, firstAt); assert.equal(bundle.facility.students.length, 2); assert.equal(bundle.reports.length, 2);
  assert.equal(bundle.metadata.aggregationPolicy.periodMinutes, 10);
  assert.equal(bundle.reports[0].facts.focus.value, 80);
  assert.match(bundle.reports[1].summary, /학습 시작 기록이 없어/);
  assert(bundle.evidenceSelections.every((selection) => selection.status === "unconfigured"));
  assert.equal(fixture.dispatches.length, 0); assert.equal(fixture.metadataRequests.length, 0);
  assert(bundle.reports.every((report) => !Object.hasOwn(report, "confirmed") && !Object.hasOwn(report, "review")));
  const original = structuredClone(bundle); result.bundle.reports[0].summary = "mutated caller copy";
  assert.deepEqual(await fixture.repository.getRevision("facility-a", "2026-11-03", 1), original);
});

test("before22 is not due, no input read occurs, and invalid automatic correction slots are rejected", async () => {
  const fixture = createPublicationFixture(); fixture.now = "2026-11-03T12:59:59.999Z";
  assert.equal((await publish(fixture)).status, "not_due"); assert.equal(fixture.reads.length, 0);
  fixture.now = "2026-11-04T00:00:00.000Z";
  assert.equal((await publish(fixture, "correction_09")).status, "invalid_configuration");
  assert.equal(fixture.repository.snapshot().bundles.size, 0);
});

test("concurrent retries commit one complete first revision and one set of durable intents", async () => {
  const fixture = createPublicationFixture();
  const results = await Promise.all(Array.from({ length: 6 }, () => publish(fixture, "first_22", testEvidencePolicy)));
  assert.equal(results.filter((result) => result.status === "published").length, 1);
  assert.equal(results.filter((result) => result.status === "duplicate").length, 5);
  assert.equal(new Set(results.map((result) => result.bundle.facility.facilityReportId)).size, 1);
  const state = fixture.repository.snapshot();
  assert.equal(state.bundles.size, 1); assert.equal(state.studentReports.size, 2); assert.equal(state.slots.size, 1); assert.equal(state.intents.size, 2);
  assert([...state.intents.values()].every((entry) => entry.status === "request_registered"));
});

test("a write/commit failure exposes no student, center, slot or evidence fragment and retries safely", async () => {
  for (const mode of ["mid_write", "commit"]) {
    const fixture = createPublicationFixture();
    if (mode === "mid_write") fixture.repository.failAfterWrites = 3; else fixture.repository.failBeforeCommit = true;
    assert.deepEqual(await publish(fixture, "first_22", testEvidencePolicy), { status: "retryable_error", reason: "repository_failed" });
    const failed = fixture.repository.snapshot();
    for (const records of Object.values(failed)) assert.equal(records.size, 0);
    assert.equal(fixture.dispatches.length, 0);
    fixture.repository.failAfterWrites = null; fixture.repository.failBeforeCommit = false;
    assert.equal((await publish(fixture, "first_22", testEvidencePolicy)).status, "published");
    assert.equal(fixture.repository.snapshot().bundles.size, 1);
  }
});

test("unchanged02 including retransmissions and only nonanalysis arrivals leaves the first body unchanged", async () => {
  const fixture = createPublicationFixture(); const first = await publish(fixture);
  fixture.input.captures.push(structuredClone(fixture.input.captures[0]));
  fixture.input.observations.push(structuredClone(fixture.input.observations[0])); addNonanalysis(fixture);
  fixture.input.captures.reverse(); fixture.input.observations.reverse(); fixture.now = supplementAt;
  const supplement = await publish(fixture, "supplement_02");
  assert.equal(supplement.status, "unchanged"); assert.deepEqual(supplement.bundle, first.bundle);
  assert.equal(fixture.repository.snapshot().bundles.size, 1); assert.equal(fixture.repository.snapshot().slots.size, 2);
  assert.equal((await publish(fixture, "supplement_02")).status, "unchanged");
});

test("different-day photos and receipts after02 do not trigger a supplement", async () => {
  const fixture = createPublicationFixture(); const first = await publish(fixture);
  const other = structuredClone(fixture.input.captures[0]);
  Object.assign(other.submission, { captureId: "next-period", capturedAt: lateAt, sessionId: "next-session" });
  other.receivedAt = "2026-11-03T14:01:00.000Z"; fixture.input.captures.push(other);
  const future = structuredClone(fixture.input.captures[0]); future.receivedAt = "2026-11-03T18:00:00.000Z";
  future.submission.studentId = "student-b"; fixture.input.captures.push(future);
  fixture.now = supplementAt;
  const result = await publish(fixture, "supplement_02"); assert.equal(result.status, "unchanged"); assert.deepEqual(result.bundle, first.bundle);
});

test("late eligible observations create a new linked revision without rewriting first reports or confirmations", async () => {
  const fixture = createPublicationFixture(); delayObservation(fixture);
  const first = await publish(fixture); fixture.now = supplementAt;
  const supplement = await publish(fixture, "supplement_02");
  assert.equal(supplement.status, "published"); assert.equal(supplement.bundle.facility.revision, 2);
  assert.equal(supplement.bundle.metadata.publicationKind, "supplement");
  assert.equal(supplement.bundle.facility.dataCutoff, supplementAt);
  assert.equal(first.bundle.reports[0].facts.metrics.person_visible.denominator, 4);
  assert.equal(supplement.bundle.reports[0].facts.metrics.person_visible.denominator, 5);
  assert.deepEqual(supplement.bundle.reports[0].supersedes, { reportId: first.bundle.reports[0].reportId, revision: 1 });
  assert.notDeepEqual(supplement.bundle.reports[0].revision, first.bundle.reports[0].revision);
  assert.equal(Object.hasOwn(supplement.bundle.reports[0], "confirmed"), false);
  assert.deepEqual(await fixture.repository.getRevision("facility-a", "2026-11-03", 1), first.bundle);
});

test("effective session corrections are revision inputs even when observation metrics stay equal", async () => {
  const fixture = createPublicationFixture(); const first = await publish(fixture);
  const correction = structuredClone(fixture.input.sessions.events[0]);
  correction.eventRevision = 2; correction.reason.code = "corrected"; correction.receivedAt = lateAt;
  fixture.input.sessions.events.push(correction); fixture.now = supplementAt;
  const supplement = await publish(fixture, "supplement_02");
  assert.equal(supplement.status, "published");
  assert.deepEqual(supplement.bundle.reports[0].facts.metrics, first.bundle.reports[0].facts.metrics);
  assert.notEqual(supplement.bundle.metadata.inputSemanticHash, first.bundle.metadata.inputSemanticHash);
});

test("capture identity conflicts outside the day still change the current report rather than vanish in no-op filtering", async () => {
  for (const capturedAt of [at(-100), lateAt]) {
    const fixture = createPublicationFixture(); await publish(fixture);
    const conflict = structuredClone(fixture.input.captures[0]);
    conflict.submission.capturedAt = capturedAt; conflict.submission.sessionId = "other-session"; conflict.receivedAt = lateAt;
    fixture.input.captures.push(conflict); fixture.now = supplementAt;
    const result = await publish(fixture, "supplement_02"); assert.equal(result.status, "published");
    const student = result.bundle.reports.find((report) => report.facts.studentId === "student-a");
    assert.equal(student.facts.focus.value, null); assert(student.facts.limitations.includes("conflicting_capture"));
    assert.equal(student.facts.metrics.person_visible.denominator, 4);
  }
});

test("policy changes cannot silently republish an operating day", async () => {
  const fixture = createPublicationFixture(); await publish(fixture);
  fixture.input.policy.quality.minPresenceObservations = 2; fixture.now = supplementAt;
  assert.deepEqual(await publish(fixture, "supplement_02"), { status: "policy_change_requires_command" });
  assert.equal(fixture.repository.snapshot().bundles.size, 1); assert.equal(fixture.repository.snapshot().slots.size, 1);
});

test("sealed slots reject subsequent input corrections and delayed retries do not advance the cutoff", async () => {
  const fixture = createPublicationFixture(); const first = await publish(fixture);
  fixture.now = supplementAt; await publish(fixture, "supplement_02");
  fixture.input.observations[0].revision.submission.factors.phone_interaction = "yes";
  fixture.now = "2026-11-04T00:00:00.000Z";
  const result = await publish(fixture, "supplement_02"); assert.equal(result.status, "slot_locked");
  assert.deepEqual(result.bundle, first.bundle); assert.equal(fixture.reads.at(-1).dataCutoff, supplementAt);
  assert.equal(fixture.repository.snapshot().bundles.size, 1);
});

test("02 recovers a failed first publication with its original cutoff before producing a supplement", async () => {
  const fixture = createPublicationFixture(); delayObservation(fixture); fixture.readFailure = true;
  assert.equal((await publish(fixture)).status, "retryable_error");
  fixture.readFailure = false; fixture.now = supplementAt;
  const result = await publish(fixture, "supplement_02");
  assert.equal(result.status, "published"); assert.equal(result.recoveredFirst.metadata.publicationKind, "delayed_first");
  assert.equal(result.recoveredFirst.facility.publicationSlot, "first_22");
  assert.equal(result.recoveredFirst.facility.dataCutoff, firstAt); assert.equal(result.bundle.facility.dataCutoff, supplementAt);
  assert.equal(result.recoveredFirst.reports[0].facts.metrics.person_visible.denominator, 4);
  assert.equal(result.bundle.reports[0].facts.metrics.person_visible.denominator, 5);
  assert.equal(fixture.repository.snapshot().bundles.size, 2);
});

test("02 recovery without changed data publishes only a delayed first and marks02 unchanged", async () => {
  const fixture = createPublicationFixture(); fixture.now = supplementAt;
  const result = await publish(fixture, "supplement_02");
  assert.equal(result.status, "unchanged"); assert.equal(result.bundle.metadata.publicationKind, "delayed_first");
  assert.equal(fixture.repository.snapshot().bundles.size, 1);
});

test("missing roster never becomes a complete publication; failed students remain in a partial manifest", async () => {
  const fixture = createPublicationFixture(); fixture.input.rosterPages = [createUnavailableRosterFixture()];
  const unavailable = await publish(fixture); assert.equal(unavailable.status, "roster_unavailable");
  assert.equal(fixture.repository.snapshot().bundles.size, 0);
  const partial = createPublicationFixture(); partial.input.policy.maxExpectedSlots = 2;
  const result = await publish(partial); assert.equal(result.status, "published");
  assert.equal(result.bundle.facility.publicationState, "limited");
  assert.equal(result.bundle.facility.students.length, 2); assert.equal(result.bundle.reports.length, 1);
  assert.deepEqual(result.bundle.facility.students[0], { status: "failed", studentId: "student-a", reason: "processing_failed" });
  assert.equal(result.bundle.counts.processingFailedStudents, 1);
});

test("provider period/window/cutoff mismatch is rejected before any publication", async () => {
  for (const mismatch of ["period", "window", "cutoff"]) {
    const fixture = createPublicationFixture(); const read = fixture.ports.input.read;
    fixture.ports.input.read = async (request) => {
      const value = await read(request);
      if (mismatch === "period") value.period.facilityId = "facility-b";
      if (mismatch === "window") { value.policy.scope = "window"; value.window.end = at(4); }
      if (mismatch === "cutoff") value.dataCutoff = supplementAt;
      return value;
    };
    assert.equal((await publish(fixture)).status, "invalid_input"); assert.equal(fixture.repository.snapshot().bundles.size, 0);
  }
});

test("evidence is registered at report creation with limits and offline delivery cannot block publication", async () => {
  const fixture = createPublicationFixture(); fixture.dispatchFailure = true;
  const result = await publish(fixture, "first_22", testEvidencePolicy);
  assert.equal(result.status, "published"); assert.equal(fixture.dispatches.length, 1);
  const state = fixture.repository.snapshot(); assert.equal(state.intents.size, 2);
  assert([...state.intents.values()].every((entry) => entry.status === "pending" && entry.attempts === 1));
  const a = result.bundle.evidenceSelections.find((selection) => selection.studentId === "student-a");
  assert.equal(a.intentIds.length, 2); assert(a.issues.some((issue) => issue.reason === "selection_limit"));
  assert.equal(result.bundle.reports[0].facts.metrics.person_visible.denominator, 5);
  assert.equal(result.bundle.reports[0].evidenceRefs.length, 5);
  const before = structuredClone(result.bundle);
  fixture.dispatchFailure = false; await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  assert([...fixture.repository.snapshot().intents.values()].every((entry) => entry.status === "request_registered"));
  assert.deepEqual(await fixture.repository.getLatest("facility-a", "2026-11-03"), before);
});

test("unavailable or mismatched metadata yields explicit unacquired evidence while preserving the label report", async () => {
  const fixture = createPublicationFixture();
  fixture.ports.evidence.resolveMetadata = async (candidates) => candidates.map((candidate) => ({ ...candidate,
    captureId: "wrong-capture", deviceId: "wrong-device", byteSize: 100, mimeType: "image/jpeg" }));
  const result = await publish(fixture, "first_22", testEvidencePolicy);
  assert.equal(result.status, "published"); assert.equal(fixture.repository.snapshot().intents.size, 0);
  assert.equal(result.bundle.evidenceSelections[0].status, "metadata_unavailable");
  assert.equal(fixture.dispatches.length, 0);
});

function useBoundCaptureMetadata(fixture) {
  fixture.ports.evidence.resolveMetadata = async (candidates) => {
    fixture.metadataRequests.push(structuredClone(candidates));
    return candidates.map((candidate) => {
      const capture = fixture.input.captures.find((value) => value.submission.captureId === candidate.captureId).submission;
      return { ...capture.imageRef, facilityId: capture.facilityId, studentId: capture.studentId,
        captureId: capture.captureId, deviceId: capture.deviceId, byteSize: 100, mimeType: "image/jpeg" };
    });
  };
}

test("V03: an earlier nonanalysis image record cannot replace a stable finding's actual capture binding", async () => {
  const fixture = createPublicationFixture();
  const general = structuredClone(fixture.input.captures[0]);
  Object.assign(general.submission, { captureId: "unrelated-general", capturedAt: at(-1), capturePurpose: "general",
    analysisEligibility: "ineligible", analysisSlotId: null });
  general.receivedAt = at(-0.5); fixture.input.captures.push(general);
  const before = structuredClone(fixture.input);
  const result = await publish(fixture, "first_22", testEvidencePolicy);
  assert.equal(result.status, "published");
  const state = fixture.repository.snapshot();
  const candidate = [...state.evidenceSelections.values()][0].work.candidates.find((value) => value.evidenceId === "evidence-0");
  assert.equal(candidate.captureId, "capture-0"); assert.equal(candidate.capturedAt, at(0));
  assert.equal(candidate.deviceId, fixture.input.captures[0].submission.deviceId);
  assert.equal(fixture.metadataRequests[0].find((value) => value.evidenceId === "evidence-0").captureId, "capture-0");
  assert([...state.intents.values()].some((entry) => entry.intent.captureId === "capture-0"));
  assert(candidate.findingIds.some((id) => result.bundle.reports[0].content.supportingFacts.findings
    .some((finding) => finding.findingId === id && finding.kind === "stable_study_observation")));
  assert.deepEqual(fixture.input, before);
});

test("episode image binding rejects raw aliases outside the actual eligible source rows", async () => {
  for (const scenario of ["nonanalysis", "other_day", "after_cutoff", "excluded", "capture_conflict"]) {
    const fixture = createPublicationFixture(["no", "no", "no", "no", "no"]);
    const shared = structuredClone(fixture.input.captures[1].submission.imageRef);
    const decoy = structuredClone(fixture.input.captures[0]); decoy.submission.imageRef = shared;
    decoy.submission.captureId = `decoy-${scenario}`; decoy.submission.capturedAt = at(0.25); decoy.receivedAt = at(0.3);
    if (scenario === "nonanalysis") Object.assign(decoy.submission,
      { capturePurpose: "general", analysisEligibility: "ineligible", analysisSlotId: null });
    if (scenario === "other_day") decoy.submission.capturedAt = at(-1);
    if (scenario === "after_cutoff") decoy.receivedAt = lateAt;
    if (scenario === "excluded") decoy.timeTrust = "unverified";
    if (scenario === "capture_conflict") {
      fixture.input.captures[0].submission.imageRef = shared;
      decoy.submission.captureId = "capture-0"; decoy.submission.capturedAt = at(-1);
    }
    fixture.input.captures.unshift(decoy); useBoundCaptureMetadata(fixture);
    const result = await publish(fixture, "first_22", testEvidencePolicy);
    assert.equal(result.status, "published", scenario);
    const state = fixture.repository.snapshot(); const report = result.bundle.reports[0];
    const candidate = [...state.evidenceSelections.values()][0].work.candidates.find((value) => value.evidenceId === shared.evidenceId);
    assert.equal(candidate.captureId, "capture-1", scenario); assert.equal(candidate.capturedAt, at(1), scenario);
    assert(candidate.episodeIds.length > 0, scenario);
    assert(candidate.episodeIds.every((id) => report.facts.episodes.some((episode) => episode.episodeId === id
      && episode.captureIds.includes(candidate.captureId))), scenario);
    assert([...state.intents.values()].some((entry) => entry.intent.captureId === "capture-1"), scenario);
    assert(![...state.intents.values()].some((entry) => entry.intent.captureId === decoy.submission.captureId), scenario);
  }
});

test("stable evidence cannot bind to an earlier valid row that did not supply a positive study cue", async () => {
  const fixture = createPublicationFixture();
  fixture.input.observations[0].revision.submission.factors.reading_or_writing = "no";
  fixture.input.captures[1].submission.imageRef = structuredClone(fixture.input.captures[0].submission.imageRef);
  useBoundCaptureMetadata(fixture);
  const result = await publish(fixture, "first_22", testEvidencePolicy); assert.equal(result.status, "published");
  const candidate = [...fixture.repository.snapshot().evidenceSelections.values()][0].work.candidates
    .find((value) => value.evidenceId === "evidence-0");
  assert.equal(candidate.captureId, "capture-1"); assert.equal(candidate.findingIds.length, 1);
  assert.deepEqual(candidate.episodeIds, []);
  assert([...fixture.repository.snapshot().intents.values()].some((entry) => entry.intent.captureId === "capture-1"));
});

test("shared eligible image chooses a deterministic supporting capture and only its actual episode links", async () => {
  const outputs = [];
  for (const reverse of [false, true]) {
    const fixture = createPublicationFixture(); fixture.input.policy.periodMinutes = 1;
    for (const index of [0, 1, 3, 4]) fixture.input.observations[index].revision.submission.factors.phone_interaction = "yes";
    fixture.input.captures[3].submission.imageRef = structuredClone(fixture.input.captures[0].submission.imageRef);
    if (reverse) { fixture.input.captures.reverse(); fixture.input.observations.reverse(); }
    useBoundCaptureMetadata(fixture);
    const result = await publish(fixture, "first_22", testEvidencePolicy); assert.equal(result.status, "published");
    const state = fixture.repository.snapshot();
    const candidate = [...state.evidenceSelections.values()][0].work.candidates.find((value) => value.evidenceId === "evidence-0");
    assert.equal(candidate.captureId, "capture-0"); assert.equal(candidate.episodeIds.length, 1); assert.equal(candidate.findingIds.length, 1);
    const episodes = result.bundle.reports[0].facts.episodes;
    assert(episodes.find((episode) => episode.episodeId === candidate.episodeIds[0]).captureIds.includes("capture-0"));
    assert(!candidate.episodeIds.includes(episodes.find((episode) => episode.captureIds.includes("capture-3")).episodeId));
    outputs.push({ candidate, intents: [...state.intents.values()].map((entry) => entry.intent) });
  }
  assert.deepEqual(outputs[0], outputs[1]);
});

test("wrong alias metadata cannot change the saved capture, and later metadata recovers that original binding", async () => {
  const fixture = createPublicationFixture();
  const general = structuredClone(fixture.input.captures[0]);
  Object.assign(general.submission, { captureId: "general-alias", capturedAt: at(-1), capturePurpose: "general",
    analysisEligibility: "ineligible", analysisSlotId: null });
  general.receivedAt = at(-0.5); fixture.input.captures.unshift(general);
  // The fixture resolver deliberately looks up the first raw image match, reproducing the wrong provider response.
  const policy = { ...testEvidencePolicy, maxPerStudent: 5, maxPerReport: 5, maxBytesPerReport: 500 };
  const first = await publish(fixture, "first_22", policy); assert.equal(first.status, "published");
  const state = fixture.repository.snapshot(); const work = [...state.evidenceSelections.values()][0].work;
  assert.equal(work.candidates.find((candidate) => candidate.evidenceId === "evidence-0").captureId, "capture-0");
  assert(![...state.intents.values()].some((entry) => entry.intent.evidenceId === "evidence-0"));
  assert(first.bundle.evidenceSelections[0].issues.some((issue) => issue.evidenceId === "evidence-0" && issue.reason === "metadata_unavailable"));
  useBoundCaptureMetadata(fixture);
  await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  const recovered = [...fixture.repository.snapshot().intents.values()].filter((entry) => entry.intent.evidenceId === "evidence-0");
  assert.equal(recovered.length, 1);
  assert(recovered.every((entry) => entry.intent.captureId === "capture-0"));
  assert(![...fixture.repository.snapshot().intents.values()].some((entry) => entry.intent.captureId === "general-alias"));
  assert.deepEqual(await fixture.repository.getLatest("facility-a", "2026-11-03"), first.bundle);
});

test("metadata and dispatch have explicit time bounds and failures remain retryable without a fake acquired state", async () => {
  const metadata = createPublicationFixture(); metadata.ports.evidence.resolveMetadata = async () => new Promise(() => {});
  const shortPolicy = { ...testEvidencePolicy, metadataTimeoutMs: 5, dispatchTimeoutMs: 5 };
  const result = await publish(metadata, "first_22", shortPolicy);
  assert.equal(result.status, "published"); assert.equal(result.bundle.evidenceSelections[0].status, "metadata_unavailable");
  const dispatch = createPublicationFixture(); dispatch.ports.evidence.dispatch = async () => new Promise(() => {});
  assert.equal((await publish(dispatch, "first_22", shortPolicy)).status, "published");
  assert([...dispatch.repository.snapshot().intents.values()].every((entry) => entry.status === "pending"));
});

test("invalid evidence limits are rejected instead of enabling unbounded acquisition", async () => {
  for (const update of [{ maxBytesPerReport: -1 }, { maxPerStudent: 0.1 }, { metadataTimeoutMs: 0 }, { dispatchTimeoutMs: Number.MAX_SAFE_INTEGER }]) {
    const fixture = createPublicationFixture();
    assert.equal((await publish(fixture, "first_22", { ...testEvidencePolicy, ...update })).status, "invalid_configuration");
    assert.equal(fixture.reads.length, 0);
  }
});

test("metadata unavailable at publication stays durable and concurrent later recovery uses the same immutable revision", async () => {
  const fixture = createPublicationFixture(); const resolver = fixture.ports.evidence.resolveMetadata;
  fixture.ports.evidence.resolveMetadata = async () => [];
  const first = await publish(fixture, "first_22", testEvidencePolicy);
  assert.equal(first.status, "published"); assert.equal(fixture.repository.snapshot().intents.size, 0);
  const pending = await fixture.repository.listPendingEvidenceSelections("facility-a", "2026-11-03");
  assert.equal(pending.length, 1); assert.equal(pending[0].resolutions.filter((entry) => entry.status === "pending_metadata").length, 5);
  fixture.ports.evidence.resolveMetadata = resolver;
  await Promise.all(Array.from({ length: 5 }, () => dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100)));
  const state = fixture.repository.snapshot(); assert.equal(state.intents.size, 2); assert.equal(state.bundles.size, 1);
  const intents = [...state.intents.values()].map((entry) => entry.intent);
  assert(intents.every((intent) => intent.reportRevision === 1 && intent.facilityRevision === 1
    && intent.policyVersion === testEvidencePolicy.version && intent.selectedAt === firstAt && intent.capturedAt.startsWith("2026-11-03T00:")));
  assert.equal(await fixture.repository.listPendingEvidenceSelections("facility-a", "2026-11-03").then((states) => states.length), 0);
  assert.deepEqual(await fixture.repository.getRevision("facility-a", "2026-11-03", 1), first.bundle);
});

test("late metadata consumes the original cumulative byte budget after already selected evidence", async () => {
  const fixture = createPublicationFixture(); const resolver = fixture.ports.evidence.resolveMetadata;
  fixture.ports.evidence.resolveMetadata = async (candidates, signal) => (await resolver(candidates, signal)).filter((entry) => entry.evidenceId === "evidence-0");
  const policy = { ...testEvidencePolicy, maxPerStudent: 4, maxPerReport: 4, maxBytesPerReport: 150 };
  const first = await publish(fixture, "first_22", policy);
  assert.equal(fixture.repository.snapshot().intents.size, 1);
  fixture.ports.evidence.resolveMetadata = async (candidates, signal) => (await resolver(candidates, signal)).map((entry) =>
    ({ ...entry, byteSize: ({ "evidence-0": 100, "evidence-1": 100, "evidence-2": 40, "evidence-3": 20, "evidence-4": 10 })[entry.evidenceId] }));
  await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  const intents = [...fixture.repository.snapshot().intents.values()].map((entry) => entry.intent);
  assert.equal(intents.length, 3); assert.equal(intents.reduce((sum, intent) => sum + intent.byteSize, 0), 150);
  assert.deepEqual(intents.map((intent) => intent.evidenceId), ["evidence-0", "evidence-2", "evidence-4"]);
  assert.deepEqual(await fixture.repository.getLatest("facility-a", "2026-11-03"), first.bundle);
});

test("late metadata cannot reassign a stored report candidate to a different student or device", async () => {
  const fixture = createPublicationFixture(); const resolver = fixture.ports.evidence.resolveMetadata;
  fixture.ports.evidence.resolveMetadata = async () => [];
  await publish(fixture, "first_22", testEvidencePolicy);
  fixture.ports.evidence.resolveMetadata = async (candidates, signal) => (await resolver(candidates, signal)).map((entry) =>
    ({ ...entry, studentId: "student-b", deviceId: "other-device" }));
  await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  assert.equal(fixture.repository.snapshot().intents.size, 0);
  assert.equal((await fixture.repository.listPendingEvidenceSelections("facility-a", "2026-11-03")).length, 1);
  fixture.ports.evidence.resolveMetadata = resolver;
  await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  assert([...fixture.repository.snapshot().intents.values()].every((entry) => entry.intent.studentId === "student-a"
    && entry.intent.deviceId === "fixture-device-a"));
});

test("unchanged02 can recover image metadata for the existing first report without adding a report revision", async () => {
  const fixture = createPublicationFixture(); const resolver = fixture.ports.evidence.resolveMetadata;
  fixture.ports.evidence.resolveMetadata = async () => [];
  const first = await publish(fixture, "first_22", testEvidencePolicy);
  fixture.ports.evidence.resolveMetadata = resolver; fixture.now = supplementAt;
  const result = await publish(fixture, "supplement_02", testEvidencePolicy);
  assert.equal(result.status, "unchanged"); assert.deepEqual(result.bundle, first.bundle);
  assert.equal(fixture.repository.snapshot().bundles.size, 1); assert.equal(fixture.repository.snapshot().intents.size, 2);
  assert([...fixture.repository.snapshot().intents.values()].every((entry) => entry.intent.facilityRevision === 1));
});

test("failed late selection writes roll back both budget and intents before retry", async () => {
  const fixture = createPublicationFixture(); const resolver = fixture.ports.evidence.resolveMetadata;
  fixture.ports.evidence.resolveMetadata = async () => [];
  const first = await publish(fixture, "first_22", testEvidencePolicy);
  fixture.ports.evidence.resolveMetadata = resolver; fixture.repository.failAfterWrites = 1;
  await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  assert.equal(fixture.repository.snapshot().intents.size, 0);
  const state = [...fixture.repository.snapshot().evidenceSelections.values()][0];
  assert(state.resolutions.every((entry) => entry.status === "pending_metadata"));
  fixture.repository.failAfterWrites = null;
  await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  assert.equal(fixture.repository.snapshot().intents.size, 2);
  assert.deepEqual(await fixture.repository.getLatest("facility-a", "2026-11-03"), first.bundle);
});

test("lost dispatch acknowledgement retries the same durable intent IDs without changing report content", async () => {
  const fixture = createPublicationFixture(); fixture.repository.failDispatchRecord = true;
  const first = await publish(fixture, "first_22", testEvidencePolicy);
  assert.equal(first.status, "published");
  assert([...fixture.repository.snapshot().intents.values()].every((entry) => entry.status === "pending"));
  fixture.repository.failDispatchRecord = false;
  await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  assert.deepEqual(fixture.dispatches[1].map((intent) => intent.intentId), fixture.dispatches[0].map((intent) => intent.intentId));
  assert.deepEqual(await fixture.repository.getLatest("facility-a", "2026-11-03"), first.bundle);
});

test("outbox queries cannot route another facility's work or intents into this request", async () => {
  const fixture = createPublicationFixture(); const resolver = fixture.ports.evidence.resolveMetadata;
  fixture.ports.evidence.resolveMetadata = async () => [];
  await publish(fixture, "first_22", testEvidencePolicy);
  const pending = await fixture.repository.listPendingEvidenceSelections("facility-a", "2026-11-03");
  pending[0].work.facilityId = "facility-b";
  const listSelections = fixture.repository.listPendingEvidenceSelections.bind(fixture.repository);
  fixture.repository.listPendingEvidenceSelections = async () => pending; fixture.ports.evidence.resolveMetadata = resolver;
  await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  assert.equal(fixture.repository.snapshot().intents.size, 0); assert.equal(fixture.dispatches.length, 0);
  fixture.repository.listPendingEvidenceSelections = listSelections;
  fixture.dispatchFailure = true; await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100);
  const intents = await fixture.repository.listPendingEvidence("facility-a", "2026-11-03");
  intents[0].facilityId = "facility-b"; fixture.repository.listPendingEvidence = async () => intents;
  const attempts = fixture.dispatches.length;
  assert.deepEqual(await dispatchPendingReportEvidence(fixture.ports, "facility-a", "2026-11-03", 100), { status: "pending", attempted: 0 });
  assert.equal(fixture.dispatches.length, attempts);
});

test("a failed02 read after successful recovery explicitly returns the already published delayed first", async () => {
  const fixture = createPublicationFixture(); fixture.now = supplementAt;
  const read = fixture.ports.input.read; let calls = 0;
  fixture.ports.input.read = async (request) => { if (++calls === 2) throw new Error("Supplement provider unavailable"); return read(request); };
  const result = await publish(fixture, "supplement_02");
  assert.equal(result.status, "retryable_error"); assert.equal(result.recoveredFirst.metadata.publicationKind, "delayed_first");
  assert.equal(result.recoveredFirst.facility.dataCutoff, firstAt); assert.equal(fixture.repository.snapshot().bundles.size, 1);
});
