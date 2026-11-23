import { createHash } from "node:crypto";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { parseArgs } from "node:util";
import { setImmediate as yieldTurn } from "node:timers/promises";
import {
  buildStudyRecentStateSnapshot,
  canonicalStudyInterval,
  decodeStudyFactorState,
  summarizeStudyInterval,
} from "../../packages/contracts/dist/index.js";

const root = fileURLToPath(new URL("../../", import.meta.url));
const scenarioPath = new URL("../../backend/test/support/device-first-load/replay-scenario.json", import.meta.url);
export const scenario = JSON.parse(await readFile(scenarioPath, "utf8"));

const intervalMs = 15 * 60 * 1000;
const studyPolicy = {
  quality: { minPresenceObservations: 1, minReceivedCoverage: 0.5, minPresenceCoverage: 0.5, minDistinctPeriods: 1 },
  qualityApproved: false,
  attention: null,
  absence: null,
};
const iso = ms => new Date(ms).toISOString();
const hash = value => createHash("sha256").update(canonicalStudyInterval(value)).digest("hex");

export function factorCode(seconds) {
  const block = Math.floor(seconds / scenario.labelBlockSeconds);
  return scenario.factorCodes[block % scenario.factorCodes.length];
}

export function semanticVector() {
  const value = { seconds: scenario.vectorSeconds, codes: scenario.vectorSeconds.map(factorCode) };
  return { ...value, sha256: hash(value) };
}

export function boundaries(start, end, periodStart) {
  const windows = [];
  for (let left = start; left < end;) {
    const nextQuarter = periodStart + (Math.floor((left - periodStart) / intervalMs) + 1) * intervalMs;
    const right = Math.min(end, nextQuarter);
    windows.push([left, right]);
    left = right;
  }
  return windows;
}

export function studentReplay(index, cadenceSeconds, {
  hours = scenario.hours,
  anchor = Date.parse(scenario.serializerAnchor),
} = {}) {
  if (
    !Number.isSafeInteger(index) || index < 0 || !scenario.cadencesSeconds.includes(cadenceSeconds)
    || !Number.isFinite(hours) || hours <= 0 || hours > scenario.hours || !Number.isFinite(anchor)
  ) throw new Error("invalid_replay");
  const scope = {
    facilityId: "load-facility",
    studentId: `student-${index}`,
    deviceId: `device-${index}`,
    sessionId: `session-${index}`,
    captureStreamId: `stream-${index}`,
    planId: `plan-${index}`,
    policyReceiptId: `policy-${index}`,
  };
  const period = {
    facilityId: scope.facilityId,
    serviceDate: scenario.serviceDate,
    start: scenario.periodStart,
    end: scenario.periodEnd,
    timezone: scenario.timezone,
    dayPolicyVersion: "load-day-v1",
  };
  const end = anchor + hours * 3600000;
  const step = cadenceSeconds * 1000;
  const periodStart = Date.parse(period.start);
  if (anchor < periodStart || end > Date.parse(period.end)) throw new Error("outside_operating_day");
  return { scope, period, anchor, end, step, count: Math.ceil((end - anchor) / step), windows: boundaries(anchor, end, periodStart) };
}

export function rawBodies(replay, ordinal) {
  const { facilityId, studentId, deviceId, sessionId, captureStreamId, planId } = replay.scope;
  const capturedAt = iso(replay.anchor + ordinal * replay.step);
  const id = `capture-${studentId}-${ordinal}`;
  const capture = {
    schemaVersion: 1, captureId: id, captureSequence: ordinal, facilityId, studentId, deviceId, sessionId,
    capturedAt, captureStreamId, capturePurpose: "study_analysis", samplingPolicyVersion: "load-sampling-v1",
    analysisScheduleVersion: "load-analysis-v1", analysisSlotId: `${planId}_${ordinal}`, analysisEligibility: "eligible",
    clockSyncId: `clock-${studentId}`, clockUncertaintyMs: 10000, targetScope: "assigned_study_place", imageRef: null,
  };
  const analysis = {
    scope: { facilityId, studentId, deviceId },
    submission: {
      schemaVersion: 1, observationId: `observation-${studentId}-${ordinal}`, captureId: id, analysisRevision: 1,
      analyzedAt: iso(Date.parse(capturedAt) + 10025), inferenceStatus: "success",
      factors: decodeStudyFactorState(factorCode(ordinal * replay.step / 1000)), failureReason: null,
      model: scenario.model, focus: null,
    },
  };
  return [capture, analysis];
}

export function compactBatch(replay, index) {
  const { scope, period, step, anchor } = replay;
  const [left, right] = replay.windows[index];
  const first = Math.ceil((left - anchor) / step);
  const count = Math.ceil((right - anchor) / step) - first;
  const samples = Array.from({ length: count }, (_, offset) => {
    const ordinal = first + offset;
    return {
      at: iso(anchor + ordinal * step), slotOrdinal: ordinal, status: "eligible",
      factors: decodeStudyFactorState(factorCode(ordinal * step / 1000)),
      captured: true, received: true, targetEligible: true, compatible: true,
      authorizedPhoneStudy: false, contiguousToPrevious: ordinal > 0, historyOriginKnown: ordinal === 0,
      exclusionReasons: [],
    };
  });
  return summarizeStudyInterval({
    schemaVersion: 1, mode: "interval-v1", batchId: `batch-${scope.studentId}-${index}`,
    intervalId: `interval-${scope.studentId}-${index}`, revision: 1, previousRevisionHash: null,
    scope, period, window: { start: iso(left), end: iso(right) },
    policy: {
      aggregationVersion: "load-aggregate-v1", samplingPolicyVersion: "load-sampling-v1",
      analysisScheduleVersion: "load-analysis-v1", cadenceMs: step,
      qualityPeriodMinutes: scenario.qualityPeriodMinutes, model: scenario.model,
    },
    clock: { clockSyncId: `clock-${scope.studentId}`, clockUncertaintyMs: 10000 },
    coverage: {
      expectedFirstSlotOrdinal: first, expectedObservations: count, expectedCapturedObservations: count,
      coveredPresenceObservations: samples.filter(sample => sample.factors.person_visible !== "unknown").length,
    },
    sessionState: "observed", candidates: [], limitations: [],
  }, samples);
}

function bodyCounter() {
  const digest = createHash("sha256");
  let bodies = 0;
  let utf8Bytes = 0;
  return {
    add(body) {
      const text = JSON.stringify(body);
      const bytes = Buffer.byteLength(text);
      bodies++;
      utf8Bytes += bytes;
      digest.update(`${bytes}:`).update(text);
    },
    finish() {
      return { bodies, utf8Bytes, sha256: digest.digest("hex") };
    },
  };
}

function validateOptions(students, hours, cadences, anchor, yieldEvery) {
  if (
    !Number.isSafeInteger(students) || students < 1 || students > scenario.students
    || !Array.isArray(cadences) || cadences.length === 0 || new Set(cadences).size !== cadences.length
    || cadences.some(cadence => !scenario.cadencesSeconds.includes(cadence))
    || !Number.isSafeInteger(yieldEvery) || yieldEvery < 1
  ) throw new Error("invalid_scale");
  studentReplay(0, cadences[0], { hours, anchor });
}

export async function measure({
  students = scenario.students,
  hours = scenario.hours,
  cadences = scenario.cadencesSeconds,
  anchor = Date.parse(scenario.serializerAnchor),
  signal,
  onProgress = () => {},
  yieldEvery = 100,
} = {}) {
  validateOptions(students, hours, cadences, anchor, yieldEvery);
  const started = performance.now();
  const startUsage = process.cpuUsage();
  const results = [];
  let complete = true;
  let sampledMaxRssAtStudentCompletion = process.memoryUsage().rss;
  for (const cadence of cadences) {
    const began = performance.now();
    const captures = bodyCounter(), analyses = bodyCounter(), syncs = bodyCounter();
    const base = bodyCounter(), recent = bodyCounter();
    let observations = 0;
    let finishedStudents = 0;
    for (let student = 0; student < students; student++) {
      if (signal?.aborted) {
        complete = false;
        break;
      }
      const replay = studentReplay(student, cadence, { hours, anchor });
      for (let ordinal = 0; ordinal < replay.count; ordinal++) {
        const [capture, analysis] = rawBodies(replay, ordinal);
        captures.add(capture);
        analyses.add(analysis);
      }
      observations += replay.count;

      const recentSources = [];
      const policyHash = hash({ scope: replay.scope, policy: studyPolicy });
      const { facilityId, studentId, deviceId } = replay.scope;
      for (let index = 0; index < replay.windows.length; index++) {
        const batch = compactBatch(replay, index);
        base.add(batch);
        recentSources.push({ batch, contentHash: hash(batch) });
        if (recentSources.length > 2) recentSources.shift();
        const snapshot = buildStudyRecentStateSnapshot({
          snapshotId: `recent-${student}-${index}`,
          scope: { facilityId, studentId, deviceId },
          policyHash,
        }, recentSources, studyPolicy);
        recent.add(snapshot);
        syncs.add({ schemaVersion: 1, batch, recentState: snapshot });
      }
      finishedStudents++;
      const rss = process.memoryUsage().rss;
      sampledMaxRssAtStudentCompletion = Math.max(sampledMaxRssAtStudentCompletion, rss);
      if (finishedStudents % yieldEvery === 0) {
        await onProgress({ cadence, finishedStudents, observations, elapsedMs: performance.now() - began, rss });
        await yieldTurn();
      }
    }
    results.push({
      cadenceSeconds: cadence, requestedStudents: students, completedStudents: finishedStudents, observations,
      captures: captures.finish(), analyses: analyses.finish(), baseBatches: base.finish(),
      recentSnapshots: recent.finish(), syncEnvelopes: syncs.finish(), elapsedMs: performance.now() - began,
    });
    if (!complete) break;
  }
  return {
    schemaVersion: 1,
    status: complete ? "complete" : "partial",
    scope: "UTF-8 JSON bodies only. No HTTP, database, camera, photo or inference measurement.",
    scenarioHash: hash(scenario), semanticVector: semanticVector(),
    requested: { students, hours, cadences, anchor: iso(anchor) },
    processedObservations: results.reduce((sum, row) => sum + row.observations, 0),
    rawBodies: results.reduce((sum, row) => sum + row.captures.bodies + row.analyses.bodies, 0),
    compactIntervals: results.reduce((sum, row) => sum + row.baseBatches.bodies, 0),
    results, elapsedMs: performance.now() - started, cpuUsageMicros: process.cpuUsage(startUsage),
    sampledMaxRssAtStudentCompletion,
    environment: { node: process.version, platform: process.platform, arch: process.arch },
  };
}

async function main() {
  const { values } = parseArgs({
    options: {
      run: { type: "boolean" },
      students: { type: "string", default: String(scenario.students) },
      hours: { type: "string", default: String(scenario.hours) },
      cadences: { type: "string", default: scenario.cadencesSeconds.join(",") },
      output: { type: "string" },
    },
  });
  if (!values.run || !values.output) throw new Error("--run and a new --output directory are required");
  const output = resolve(root, values.output);
  await mkdir(output);
  const controller = new AbortController();
  const abort = () => controller.abort();
  process.once("SIGINT", abort);
  process.once("SIGTERM", abort);
  try {
    const result = await measure({
      students: Number(values.students),
      hours: Number(values.hours),
      cadences: values.cadences.split(",").map(Number),
      signal: controller.signal,
      onProgress: status => process.stdout.write(`${JSON.stringify(status)}\n`),
    });
    const summary = {
      ...result, finishedAt: new Date().toISOString(), sourceSha: process.env.RHV_LOAD_SOURCE_SHA ?? "unrecorded",
    };
    await writeFile(resolve(output, "serializer-summary.json"), `${JSON.stringify(summary, null, 2)}\n`, { flag: "wx" });
    if (result.status !== "complete") process.exitCode = 2;
  } finally {
    process.removeListener("SIGINT", abort);
    process.removeListener("SIGTERM", abort);
  }
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) await main();
