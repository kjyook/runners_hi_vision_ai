import assert from "node:assert/strict";
import test from "node:test";
import { createIdentityFixture, createServerAccessContext, createSessionFixture, serviceFixtureNow } from "@runners-high/contracts";
import { ObservationIntakeService, selectObservationRevision } from "../dist/observations/intake.js";
import { IntakeMemoryRepository } from "./support/intake-memory.mjs";

const scope = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a" };
const otherScope = { facilityId: "facility-a", studentId: "student-b", deviceId: "device-b" };
const scopeOf = (record) => ({ facilityId: record.facilityId, studentId: record.studentId, deviceId: record.deviceId });
const capturedAt = "2026-11-03T02:00:00.000Z";
const later = "2026-11-03T04:00:00.000Z";
const model = { modelId: "model-v1", modelArtifactSha256: "a".repeat(64), preprocessVersion: "preprocess-v1", decisionPolicyHash: "b".repeat(64) };

test("stored capture link enums reject arrays instead of hiding invalid data as no eligible observation", () => {
  const policy = { captureId: "capture-a", dataCutoff: serviceFixtureNow, compatibility: "all" };
  for (const label of ["pending_capture", "linked", "scope_conflict"]) {
    const invalid = { scope, revision: { submission: observation(), receivedAt: serviceFixtureNow, compatibility: "compatible" },
      captureLink: [label], captureReceivedAt: null };
    assert.deepEqual(selectObservationRevision([invalid], policy), { status: "unresolved", reason: "invalid_input" });
  }
});
function capture(overrides = {}) {
  return { schemaVersion: 1, captureId: "capture-a", ...scope, captureSequence: 1, sessionId: "study-a",
    capturedAt, captureStreamId: "stream-a", capturePurpose: "study_analysis", samplingPolicyVersion: "sampling-v1",
    analysisScheduleVersion: "analysis-v1", analysisSlotId: null, analysisEligibility: "eligible",
    clockSyncId: null, clockUncertaintyMs: null, targetScope: "assigned_study_place", imageRef: null, ...overrides };
}
function observation(overrides = {}) {
  return { schemaVersion: 1, observationId: "observation-a", captureId: "capture-a", analysisRevision: 1,
    analyzedAt: "2026-11-03T02:00:01.000Z", inferenceStatus: "success",
    factors: { person_visible: "yes", phone_interaction: "no", head_down: "yes", reading_or_writing: "unknown", desk_resting: "no" },
    failureReason: null, model: { ...model }, focus: null, ...overrides };
}
function event(overrides = {}) {
  return { schemaVersion: 1, eventId: "event-a", sessionId: "study-a", ...scope, sequence: 1, eventRevision: 1,
    kind: "start", occurredAt: capturedAt, reason: { origin: "manual", code: null }, clockSyncId: null, clockUncertaintyMs: null, ...overrides };
}
function harness() {
  const repository = new IntakeMemoryRepository();
  const state = { now: serviceFixtureNow, deviceStatus: "verified", compatibility: "compatible" };
  const ports = {
    clock: { now: () => state.now }, repository,
    devices: { authorize: async (request) => state.deviceStatus === "verified"
      ? { status: "verified", binding: { ...request } } : { status: state.deviceStatus } },
    attribution: {
      assessCapture: async (submission) => ({ scope: scopeOf(submission), captureId: submission.captureId,
        capturedAt: submission.capturedAt, sessionId: submission.sessionId,
        associationStatus: submission.sessionId === null ? "outside_session" : "matched",
        assignmentRevision: submission.sessionId === null ? null : "assignment-v1", timeTrust: "unverified" }),
      assessSessionEvent: async (submission) => ({ scope: scopeOf(submission), eventId: submission.eventId,
        sessionId: submission.sessionId, occurredAt: submission.occurredAt, timeTrust: "unverified" }),
    },
    compatibility: { assess: async () => state.compatibility },
  };
  const context = (accountId = "student-account-a", change = (directory) => directory) => {
    const result = createServerAccessContext({ directory: change(createIdentityFixture()), session: createSessionFixture(accountId) }, state.now);
    assert.equal(result.ok, true);
    return result.value;
  };
  return { repository, state, ports, context, service: new ObservationIntakeService(ports) };
}

test("capture and observation accept label metadata without a photo and keep original unverified capture time", async () => {
  const h = harness();
  const first = await h.service.ingestCapture(capture(), h.context());
  assert.equal(first.status, "accepted");
  assert.equal(first.record.submission.imageRef, null);
  assert.equal(first.record.submission.capturedAt, capturedAt);
  assert.equal(first.record.receivedAt, serviceFixtureNow);
  assert.equal(first.record.timeTrust, "unverified");
  assert.equal(first.record.associationStatus, "matched");
  const result = await h.service.ingestObservation({ scope, submission: observation() }, h.context());
  assert.equal(result.status, "accepted");
  assert.equal(result.record.captureLink, "linked");
  assert.equal(h.repository.snapshot().observations.size, 1);
});

test("reverse arrival keeps pending observation receipt/owner and binds only when its capture arrives", async () => {
  const h = harness();
  const first = await h.service.ingestObservation({ scope, submission: observation() }, h.context());
  assert.equal(first.status, "accepted");
  assert.equal(first.record.captureLink, "pending_capture");
  h.state.now = later;
  assert.equal((await h.service.ingestCapture(capture(), h.context())).status, "accepted");
  const stored = h.repository.snapshot().observations.get("observation-a");
  assert.equal(stored.captureLink, "linked");
  assert.equal(stored.revision.receivedAt, serviceFixtureNow);
  assert.deepEqual(stored.scope, scope);
  assert.equal(stored.captureReceivedAt, later);
  assert.equal(selectObservationRevision([stored], { captureId: "capture-a", dataCutoff: serviceFixtureNow, compatibility: "all" }).status, "unavailable");
});

test("pending observation cannot be claimed by another authenticated student; conflicting metadata is quarantined", async () => {
  const h = harness();
  await h.service.ingestObservation({ scope, submission: observation() }, h.context());
  const result = await h.service.ingestCapture(capture(otherScope), h.context("student-account-b"));
  assert.deepEqual(result, { status: "conflict", reason: "identity_conflict" });
  const snapshot = h.repository.snapshot();
  assert.equal(snapshot.captures.size, 0);
  assert.equal(snapshot.observations.get("observation-a").captureLink, "scope_conflict");
  assert.deepEqual(snapshot.observations.get("observation-a").scope, scope);
});

test("simultaneous duplicates create one capture/revision and retries retain first canonical ID/receipt", async () => {
  const h = harness();
  const captures = await Promise.all(Array.from({ length: 12 }, () => h.service.ingestCapture(capture(), h.context())));
  assert.equal(captures.filter((r) => r.status === "accepted").length, 1);
  assert.equal(captures.filter((r) => r.status === "duplicate").length, 11);
  const results = await Promise.all(Array.from({ length: 12 }, () => h.service.ingestObservation({ scope, submission: observation() }, h.context())));
  assert.equal(results.filter((r) => r.status === "accepted").length, 1);
  assert.equal(results.filter((r) => r.status === "duplicate").length, 11);
  h.state.now = later;
  const retry = await h.service.ingestObservation({ scope, submission: observation({ observationId: "retry-new-id" }) }, h.context());
  assert.equal(retry.status, "duplicate");
  assert.equal(retry.record.revision.submission.observationId, "observation-a");
  assert.equal(retry.record.revision.receivedAt, serviceFixtureNow);
  assert.equal((await h.service.ingestObservation({ scope, submission: observation({ observationId: "retry-new-id" }) }, h.context())).status, "duplicate");
  assert.deepEqual(await h.service.ingestObservation({ scope, submission: observation({ observationId: "retry-new-id", captureId: "capture-new" }) }, h.context()),
    { status: "conflict", reason: "content_conflict" });
  assert.equal((await h.service.ingestCapture(capture(), h.context())).record.receivedAt, serviceFixtureNow);
  assert.equal(h.repository.snapshot().observations.size, 1);
});

test("same ID changed content and same capture/revision changed content are conflicts", async () => {
  const h = harness();
  await h.service.ingestCapture(capture(), h.context());
  assert.deepEqual(await h.service.ingestCapture(capture({ capturedAt: "2026-11-03T01:00:00.000Z" }), h.context()),
    { status: "conflict", reason: "content_conflict" });
  await h.service.ingestObservation({ scope, submission: observation() }, h.context());
  for (const observationId of ["observation-a", "different-id"]) {
    const result = await h.service.ingestObservation({ scope, submission: observation({ observationId,
      factors: { ...observation().factors, phone_interaction: "yes" } }) }, h.context());
    assert.deepEqual(result, { status: "conflict", reason: "content_conflict" });
  }
  assert.equal(h.repository.snapshot().observations.size, 1);
});

test("identical image hashes on genuinely different capture IDs stay distinct", async () => {
  const h = harness();
  for (const suffix of ["a", "b"]) {
    assert.equal((await h.service.ingestCapture(capture({ captureId: `capture-${suffix}`,
      imageRef: { evidenceId: `evidence-${suffix}`, contentHash: "c".repeat(64) } }), h.context())).status, "accepted");
    assert.equal((await h.service.ingestObservation({ scope, submission: observation({ captureId: `capture-${suffix}`,
      observationId: `observation-${suffix}` }) }, h.context())).status, "accepted");
  }
  assert.equal(h.repository.snapshot().captures.size, 2);
  assert.equal(h.repository.snapshot().observations.size, 2);
});

test("student switch cannot reassign an old capture, including a relabeled new submission", async () => {
  const h = harness();
  assert.equal((await h.service.ingestCapture(capture(), h.context("student-account-b"))).status, "rejected");
  h.ports.attribution.assessCapture = async (input) => ({ scope, captureId: input.captureId, capturedAt: input.capturedAt,
    sessionId: input.sessionId, associationStatus: "matched", assignmentRevision: "historical-assignment", timeTrust: "unverified" });
  assert.deepEqual(await h.service.ingestCapture(capture(otherScope), h.context("student-account-b")),
    { status: "conflict", reason: "identity_conflict" });
  assert.equal(h.repository.snapshot().captures.size, 0);
});

test("forged/stale/teacher/cross-facility access and unverified or mismatched registered devices fail closed", async () => {
  const h = harness();
  for (const context of [{ accountId: "student-account-a", role: "student" }, h.context("teacher-account-a"), h.context("student-account-c")]) {
    assert.equal((await h.service.ingestCapture(capture(), context)).status, "rejected");
  }
  const stale = h.context(); h.state.now = later;
  assert.deepEqual(await h.service.ingestCapture(capture(), stale), { status: "rejected", reason: "stale_context" });
  h.state.deviceStatus = "unverified";
  assert.deepEqual(await h.service.ingestCapture(capture(), h.context()), { status: "rejected", reason: "device_unverified" });
  h.state.deviceStatus = "denied";
  assert.deepEqual(await h.service.ingestSessionEvent(event(), h.context()), { status: "rejected", reason: "device_denied" });
  h.ports.devices.authorize = async (request) => ({ status: "verified", binding: { ...request, deviceId: "some-other-device" } });
  assert.deepEqual(await h.service.ingestObservation({ scope, submission: observation() }, h.context()),
    { status: "rejected", reason: "device_scope_mismatch" });
  assert.equal(h.repository.transactions, 0);
});

test("runtime boundaries reject photo paths, blobs, client server-receipt fields and malformed envelopes", async () => {
  const h = harness();
  for (const input of [capture({ localPath: "/private/image.jpg" }), capture({ imageRef: { path: "file:///image.jpg" } }),
    capture({ receivedAt: serviceFixtureNow }), capture({ timeTrust: "verified" }), capture({ imagePayload: "base64" })]) {
    assert.equal((await h.service.ingestCapture(input, h.context())).status, "rejected");
  }
  assert.equal((await h.service.ingestObservation({ scope, submission: observation(), image: "payload" }, h.context())).status, "rejected");
  assert.equal((await h.service.ingestObservation({ scope: { ...scope, role: "student" }, submission: observation() }, h.context())).status, "rejected");
  assert.equal((await h.service.ingestSessionEvent(event({ timeTrust: "verified" }), h.context())).status, "rejected");
  assert.equal(h.repository.transactions, 0);
});

test("port exceptions or malformed server assessments return retryable errors without accepted writes", async () => {
  const cases = [
    (h) => { h.ports.clock.now = () => "not-a-time"; },
    (h) => { h.ports.devices.authorize = async () => { throw new Error("offline"); }; },
    (h) => { h.ports.devices.authorize = async () => ({ status: "verified" }); },
    (h) => { h.ports.attribution.assessCapture = async () => ({ timeTrust: "verified" }); },
    (h) => { h.ports.attribution.assessCapture = async () => { throw new Error("offline"); }; },
  ];
  for (const setup of cases) {
    const h = harness(); setup(h);
    assert.deepEqual(await h.service.ingestCapture(capture(), h.context()), { status: "retryable_error", reason: "dependency_failure" });
    assert.equal(h.repository.snapshot().captures.size, 0);
  }
  const h = harness();
  h.ports.compatibility.assess = async () => "not-compatible-state";
  assert.equal((await h.service.ingestObservation({ scope, submission: observation() }, h.context())).status, "retryable_error");
  assert.equal(h.repository.snapshot().observations.size, 0);
});

test("transaction write/commit failure rolls back both capture and pending-link changes", async () => {
  const h = harness();
  await h.service.ingestObservation({ scope, submission: observation() }, h.context());
  const original = h.repository.snapshot();
  h.repository.failAfterWrites = 2;
  assert.equal((await h.service.ingestCapture(capture(), h.context())).status, "retryable_error");
  assert.deepEqual(h.repository.snapshot(), original);
  h.repository.failAfterWrites = null; h.repository.failBeforeCommit = true;
  assert.equal((await h.service.ingestCapture(capture(), h.context())).status, "retryable_error");
  assert.deepEqual(h.repository.snapshot(), original);
  h.repository.failBeforeCommit = false;
  assert.equal((await h.service.ingestCapture(capture(), h.context())).status, "accepted");
});

test("undefined compatibility preserves unverified raw result instead of making it compatible", async () => {
  const h = harness(); h.state.compatibility = undefined;
  await h.service.ingestCapture(capture(), h.context());
  const accepted = await h.service.ingestObservation({ scope, submission: observation() }, h.context());
  assert.equal(accepted.status, "accepted");
  assert.equal(accepted.record.revision.compatibility, "unverified");
  assert.deepEqual(accepted.record.revision.submission, observation());
  assert.equal(selectObservationRevision([accepted.record], { captureId: "capture-a", dataCutoff: later, compatibility: "compatible_only" }).status, "unavailable");
});

test("revision selection pins cutoff/compatibility and selects newer failures rather than favorable old success", async () => {
  const h = harness();
  await h.service.ingestCapture(capture(), h.context());
  await h.service.ingestObservation({ scope, submission: observation() }, h.context());
  h.state.now = later;
  await h.service.ingestObservation({ scope, submission: observation({ observationId: "observation-r2", analysisRevision: 2,
    inferenceStatus: "failed", factors: null, failureReason: "model_error" }) }, h.context());
  h.state.compatibility = "incompatible";
  await h.service.ingestObservation({ scope, submission: observation({ observationId: "observation-r3", analysisRevision: 3 }) }, h.context());
  const records = [...h.repository.snapshot().observations.values()].reverse();
  const policy = { captureId: "capture-a", dataCutoff: later, compatibility: "compatible_only" };
  const selected = selectObservationRevision(records, policy);
  assert.equal(selected.status, "selected");
  assert.equal(selected.record.revision.submission.analysisRevision, 2);
  assert.equal(selected.record.revision.submission.inferenceStatus, "failed");
  assert.deepEqual(selected.policy, policy);
  assert.equal(selectObservationRevision(records, { ...policy, dataCutoff: serviceFixtureNow }).record.revision.submission.analysisRevision, 1);
  assert.equal(selectObservationRevision(records, { ...policy, compatibility: "all" }).record.revision.submission.analysisRevision, 3);
  policy.dataCutoff = "mutated-after-selection";
  assert.equal(selected.policy.dataCutoff, later);
});

test("metadata is detached and immutable across caller, adapter, response and repository", async () => {
  const h = harness();
  const input = observation();
  let release;
  h.ports.compatibility.assess = async (submission) => {
    assert.equal(Object.isFrozen(submission.model), true);
    await new Promise((resolve) => { release = resolve; });
    return "compatible";
  };
  const pending = h.service.ingestObservation({ scope: { ...scope }, submission: input }, h.context());
  while (!release) await Promise.resolve();
  input.model.modelId = "mutated-model"; input.factors.phone_interaction = "yes";
  release();
  const result = await pending;
  assert.equal(result.status, "accepted");
  assert.equal(result.record.revision.submission.model.modelId, "model-v1");
  assert.throws(() => { result.record.scope.studentId = "student-b"; }, TypeError);
  const snapshot = h.repository.snapshot(); snapshot.observations.clear();
  assert.equal(h.repository.snapshot().observations.size, 1);
});

test("pending/linked history merges independently of input order without backdating capture receipt", () => {
  const pending = { scope: { ...scope }, revision: { submission: observation({ inferenceStatus: "failed", factors: null,
    failureReason: "model_error" }), receivedAt: serviceFixtureNow, compatibility: "compatible" },
  captureLink: "pending_capture", captureReceivedAt: null };
  const linked = { ...pending, captureLink: "linked", captureReceivedAt: later };
  const policy = { captureId: "capture-a", dataCutoff: later, compatibility: "compatible_only" };
  const expected = selectObservationRevision([linked], policy);
  assert.equal(expected.status, "selected");
  assert.equal(expected.record.revision.submission.inferenceStatus, "failed");
  for (const history of [[pending, linked], [linked, pending], [linked, pending, linked], [pending, linked, pending]]) {
    assert.deepEqual(selectObservationRevision(history, policy), expected);
    for (const cutoff of ["2026-11-03T02:59:59.999Z", serviceFixtureNow, "2026-11-03T03:59:59.999Z"]) {
      assert.equal(selectObservationRevision(history, { ...policy, dataCutoff: cutoff }).status, "unavailable");
    }
    assert.equal(selectObservationRevision(history, { ...policy, dataCutoff: "2026-11-03T04:00:00.001Z" }).status, "selected");
  }
  assert.equal(pending.captureLink, "pending_capture");
  assert.equal(pending.revision.receivedAt, serviceFixtureNow);
});

test("duplicate receipts preserve the first observation receipt and actual capture receipt at the cutoff", () => {
  const linkedAt = "2026-11-03T03:30:00.000Z";
  const pending = { scope: { ...scope }, revision: { submission: observation(), receivedAt: serviceFixtureNow, compatibility: "compatible" },
    captureLink: "pending_capture", captureReceivedAt: null };
  const linkedDelivery = { ...pending, revision: { ...pending.revision, receivedAt: later }, captureLink: "linked", captureReceivedAt: linkedAt };
  const anotherDelivery = { ...linkedDelivery, revision: { ...pending.revision, receivedAt: "2026-11-03T05:00:00.000Z" } };
  const futureRevision = { ...linkedDelivery, revision: { ...linkedDelivery.revision,
    submission: observation({ observationId: "future-observation", analysisRevision: 2 }) } };
  const policy = { captureId: "capture-a", dataCutoff: linkedAt, compatibility: "compatible_only" };
  const histories = [
    [pending, linkedDelivery, anotherDelivery], [pending, anotherDelivery, linkedDelivery],
    [linkedDelivery, pending, anotherDelivery], [linkedDelivery, anotherDelivery, pending],
    [anotherDelivery, pending, linkedDelivery], [anotherDelivery, linkedDelivery, pending],
  ];
  const expected = selectObservationRevision(histories[0], policy);
  assert.equal(expected.status, "unavailable");
  const atDeliveryPolicy = { ...policy, dataCutoff: later };
  const expectedAtDelivery = selectObservationRevision(histories[0], atDeliveryPolicy);
  assert.equal(expectedAtDelivery.status, "selected");
  assert.equal(expectedAtDelivery.record.revision.receivedAt, serviceFixtureNow);
  assert.equal(expectedAtDelivery.record.captureReceivedAt, linkedAt);
  for (const history of histories) {
    assert.deepEqual(selectObservationRevision(history, policy), expected);
    assert.deepEqual(selectObservationRevision([...history, futureRevision], policy), expected);
    assert.deepEqual(selectObservationRevision(history, atDeliveryPolicy), expectedAtDelivery);
    assert.equal(selectObservationRevision(history, { ...policy, dataCutoff: "2026-11-03T03:59:59.999Z" }).status, "unavailable");
    assert.equal(selectObservationRevision(history, { ...policy, dataCutoff: "2026-11-03T03:29:59.999Z" }).status, "unavailable");
    assert.equal(selectObservationRevision(history, { ...policy, dataCutoff: "2026-11-03T02:59:59.999Z" }).status, "unavailable");
  }
  assert.equal(selectObservationRevision([linkedDelivery, anotherDelivery], policy).status, "unavailable");
});

test("later same-revision changes cannot modify past selection and become visible only at their own receipt cutoff", () => {
  const original = { scope: { ...scope }, revision: { submission: observation(), receivedAt: serviceFixtureNow, compatibility: "compatible" },
    captureLink: "linked", captureReceivedAt: "2026-11-03T02:50:00.000Z" };
  const laterCopy = { ...original, revision: { ...original.revision, receivedAt: later } };
  const cases = [
    { record: { ...laterCopy, revision: { ...laterCopy.revision, submission: observation({
      factors: { ...observation().factors, phone_interaction: "yes" } }) } }, reason: "conflicting_revision" },
    { record: { ...laterCopy, revision: { ...laterCopy.revision, compatibility: "incompatible" } }, reason: "conflicting_revision" },
    { record: { ...laterCopy, captureLink: "scope_conflict", captureReceivedAt: null }, reason: "identity_conflict" },
    { record: { ...laterCopy, captureReceivedAt: "2026-11-03T02:51:00.000Z" }, reason: "conflicting_revision" },
    { record: { ...laterCopy, scope: { ...otherScope } }, reason: "identity_conflict" },
  ];
  for (const { record, reason } of cases) {
    for (const history of [[original, record], [record, original]]) {
      for (const dataCutoff of [serviceFixtureNow, "2026-11-03T03:59:59.999Z"]) {
        const policy = { captureId: "capture-a", dataCutoff, compatibility: "compatible_only" };
        const expected = selectObservationRevision([original], policy);
        assert.equal(expected.status, "selected");
        assert.deepEqual(selectObservationRevision(history, policy), expected);
      }
      for (const dataCutoff of [later, "2026-11-03T04:00:00.001Z"]) {
        assert.deepEqual(selectObservationRevision(history, { captureId: "capture-a", dataCutoff, compatibility: "compatible_only" }),
          { status: "unresolved", reason });
      }
    }
  }
  for (const history of [[original, laterCopy], [laterCopy, original]]) {
    const policy = { captureId: "capture-a", dataCutoff: later, compatibility: "compatible_only" };
    assert.deepEqual(selectObservationRevision(history, policy), selectObservationRevision([original], policy));
  }
});

test("different immutable capture receipts in a revision conflict rather than selecting either link", () => {
  const first = { scope: { ...scope }, revision: { submission: observation(), receivedAt: serviceFixtureNow, compatibility: "compatible" },
    captureLink: "linked", captureReceivedAt: later };
  const second = { ...first, captureReceivedAt: "2026-11-03T04:01:00.000Z" };
  const pending = { ...first, captureLink: "pending_capture", captureReceivedAt: null };
  const policy = { captureId: "capture-a", dataCutoff: "2026-11-03T05:00:00.000Z", compatibility: "all" };
  for (const history of [[first, second], [second, first], [pending, first, second], [second, pending, first]]) {
    assert.deepEqual(selectObservationRevision(history, policy), { status: "unresolved", reason: "conflicting_revision" });
  }
  const duplicate = { ...first, revision: { ...first.revision, receivedAt: "2026-11-03T05:00:00.000Z" } };
  for (const history of [[first, duplicate], [duplicate, first]]) {
    const result = selectObservationRevision(history, policy);
    assert.equal(result.status, "selected");
    assert.equal(result.record.revision.receivedAt, serviceFixtureNow);
    assert.equal(result.record.captureReceivedAt, later);
  }
});

test("link history cannot overwrite a scope conflict with a usable linked state", () => {
  const base = { scope: { ...scope }, revision: { submission: observation(), receivedAt: serviceFixtureNow, compatibility: "compatible" } };
  const quarantined = { ...base, captureLink: "scope_conflict", captureReceivedAt: null };
  const linked = { ...base, captureLink: "linked", captureReceivedAt: later };
  const pending = { ...base, captureLink: "pending_capture", captureReceivedAt: null };
  const policy = { captureId: "capture-a", dataCutoff: later, compatibility: "all" };
  for (const history of [[quarantined, linked], [linked, quarantined], [pending, linked, quarantined], [quarantined, pending, linked]]) {
    assert.deepEqual(selectObservationRevision(history, policy), { status: "unresolved", reason: "identity_conflict" });
  }
});

test("session event concurrency/retry/correction preserves initial receipts and rejects sequence or scope conflicts", async () => {
  const h = harness();
  const results = await Promise.all(Array.from({ length: 8 }, () => h.service.ingestSessionEvent(event(), h.context())));
  assert.equal(results.filter((result) => result.status === "accepted").length, 1);
  assert.equal(results.filter((result) => result.status === "duplicate").length, 7);
  h.state.now = later;
  const retry = await h.service.ingestSessionEvent(event(), h.context());
  assert.equal(retry.status, "duplicate");
  assert.equal(retry.record.receivedAt, serviceFixtureNow);
  assert.equal(retry.record.occurredAt, capturedAt);
  assert.equal(retry.record.timeTrust, "unverified");
  assert.equal((await h.service.ingestSessionEvent(event({ eventRevision: 2, reason: { origin: "manual", code: "corrected" } }), h.context())).status, "accepted");
  assert.deepEqual(await h.service.ingestSessionEvent(event({ kind: "pause" }), h.context()), { status: "conflict", reason: "content_conflict" });
  assert.deepEqual(await h.service.ingestSessionEvent(event({ eventId: "another-event" }), h.context()), { status: "conflict", reason: "sequence_conflict" });
  assert.deepEqual(await h.service.ingestSessionEvent(event({ eventRevision: 3, sequence: 2 }), h.context()), { status: "conflict", reason: "sequence_conflict" });
  assert.deepEqual(await h.service.ingestSessionEvent(event({ ...otherScope, eventId: "other-student-event", sequence: 2 }), h.context("student-account-b")),
    { status: "conflict", reason: "identity_conflict" });
  assert.equal(h.repository.snapshot().events.size, 2);
});

test("session ports and transaction failures are retryable, failed writes do not persist", async () => {
  const h = harness();
  h.repository.failBeforeCommit = true;
  assert.equal((await h.service.ingestSessionEvent(event(), h.context())).status, "retryable_error");
  assert.equal(h.repository.snapshot().events.size, 0);
  h.repository.failBeforeCommit = false;
  h.ports.attribution.assessSessionEvent = async () => { throw new Error("provider offline"); };
  assert.equal((await h.service.ingestSessionEvent(event(), h.context())).status, "retryable_error");
  assert.equal(h.repository.snapshot().events.size, 0);
});
