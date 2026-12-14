import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import test from "node:test";
import { fileURLToPath } from "node:url";

// The root test runner executes before the workspace builds.
execFileSync(process.execPath, [
  fileURLToPath(new URL("../node_modules/typescript/bin/tsc", import.meta.url)),
  "-p",
  fileURLToPath(new URL("../packages/contracts/tsconfig.json", import.meta.url)),
], { stdio: "pipe" });

const {
  boundaries, compactBatch, factorCode, measure, rawBodies, scenario, semanticVector, studentReplay,
} = await import("./service/measure-device-first-storage.mjs");
const { mergeStudyIntervals, validateStudyIntervalBatch } = await import("../packages/contracts/dist/index.js");

test("counts every replay body at both cadences and preserves serialization digests", async () => {
  const options = { students: 2, hours: 0.5, cadences: [20, 60], yieldEvery: 1 };
  const first = await measure(options);
  const second = await measure(options);
  const digests = result => result.results.map(row => [
    row.captures.sha256, row.analyses.sha256, row.syncEnvelopes.sha256,
  ]);

  assert.equal(first.processedObservations, 240);
  assert.equal(first.rawBodies, 480);
  assert.equal(first.compactIntervals, 8);
  assert.equal(first.status, "complete");
  assert.deepEqual(digests(first), digests(second));
  assert.ok(first.elapsedMs > 0 && first.sampledMaxRssAtStudentCompletion > 0);
});

test("a start away from the quarter hour creates partial windows", () => {
  const replay = studentReplay(0, 20, { hours: 0.5, anchor: Date.parse("2026-11-18T04:59:30.000Z") });
  const batches = replay.windows.map((_, index) => compactBatch(replay, index));

  assert.equal(batches.length, 3);
  assert.equal(boundaries(replay.anchor, replay.end, Date.parse(replay.period.start)).length, 3);
  assert.ok(batches.every(batch => validateStudyIntervalBatch(batch).ok));
  assert.equal(batches.reduce((sum, batch) => sum + batch.summary.counts.observationsReceived, 0), 90);
  assert.equal(rawBodies(replay, 6)[1].submission.factors.phone_interaction, "yes");
  assert.equal(factorCode(360), 242);
});

test("reports only the completed portion of an interrupted replay", async () => {
  const controller = new AbortController();
  const result = await measure({
    students: 3, hours: 0.25, cadences: [20, 60], yieldEvery: 1,
    signal: controller.signal, onProgress: () => controller.abort(),
  });

  assert.equal(result.status, "partial");
  assert.equal(result.processedObservations, 45);
  assert.equal(result.rawBodies, 90);
});

test("rejects unsupported scales and times outside the service day", async () => {
  await assert.rejects(() => measure({ students: 10001 }), /invalid_scale/);
  await assert.rejects(() => measure({ cadences: [] }), /invalid_scale/);
  assert.throws(() => studentReplay(0, 20, { anchor: Date.parse("2026-11-18T12:00:00.000Z") }), /outside_operating_day/);
});

test("unknown presence keeps captures while reducing known coverage", () => {
  const replay = studentReplay(0, 20, { hours: 0.25 });
  const batch = compactBatch(replay, 0);

  assert.equal(batch.summary.counts.capturesReceived, 45);
  assert.equal(batch.summary.counts.unknownPresence, 9);
  assert.equal(batch.coverage.expectedCapturedObservations, 45);
  assert.equal(batch.coverage.coveredPresenceObservations, 36);
});

test("preserves absent, unknown and phone observations across both eight-hour cadences", () => {
  const vector = semanticVector();
  assert.deepEqual(vector.codes, scenario.vectorCodes);
  assert.equal(vector.sha256.length, 64);

  const cases = [
    { cadence: 20, total: 1440, unknown: 360, seated: 720, known: 1080 },
    { cadence: 60, total: 480, unknown: 120, seated: 240, known: 360 },
  ];
  for (const { cadence, total, unknown, seated, known } of cases) {
    const replay = studentReplay(0, cadence);
    const batches = replay.windows.map((_, index) => compactBatch(replay, index));
    for (const batch of batches) {
      assert.equal(validateStudyIntervalBatch(batch).ok, true);
      assert.equal(batch.coverage.coveredPresenceObservations, batch.summary.counts.presenceKnown);
      assert.equal(batch.coverage.expectedCapturedObservations, batch.summary.counts.capturesReceived);
    }

    const merged = mergeStudyIntervals(batches, {
      quality: { minPresenceObservations: 1, minReceivedCoverage: 0.5, minPresenceCoverage: 0.5, minDistinctPeriods: 1 },
      qualityApproved: false,
      attention: null,
      absence: null,
    });
    const { counts, captureCoverage, presenceCoverage, metrics } = merged.summary;
    assert.equal(counts.observationsReceived, total);
    assert.equal(counts.unknownPresence, unknown);
    assert.equal(counts.absent, unknown);
    assert.equal(counts.seated, seated);
    assert.equal(counts.presenceKnown, known);
    assert.equal(captureCoverage.numerator, total);
    assert.equal(presenceCoverage.numerator, known);
    assert.equal(presenceCoverage.denominator, total);
    assert.equal(metrics.phone_interaction.numerator, unknown);
    assert.equal(metrics.phone_interaction.denominator, seated);
    assert.equal(merged.focusValue, null);

    const raw = Array.from({ length: total }, (_, ordinal) => rawBodies(replay, ordinal)[1].submission.factors);
    assert.equal(raw.filter(factors => factors.person_visible === "unknown").length, unknown);
    assert.equal(raw.filter(factors => factors.person_visible === "no").length, unknown);
    assert.equal(raw.filter(factors => factors.phone_interaction === "yes").length, unknown);
  }
});
