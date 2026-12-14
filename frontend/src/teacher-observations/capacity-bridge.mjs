import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import process from "node:process";
import { Buffer } from "node:buffer";
import { validateTeacherObservationResult } from "@runners-high/contracts";
import { createTeacherObservationSource } from "./transport.ts";
const periods = process.argv[3] === "periods" ? Number(process.argv[4]) : null;
const raw = await readFile(process.argv[2], "utf8"), body = JSON.parse(raw), episodes = periods === null ? Number(process.argv[3] ?? 2160) : 1;
const checked = validateTeacherObservationResult(body);
assert.equal(checked.ok, true, `server detail with ${episodes} episodes must pass the shared codec`);
assert.equal(checked.value.observation.analysis.episodes.length, episodes);
assert.equal(checked.value.observation.analysis.summary.counts.observationsReceived, periods === null ? episodes : periods*3);
if(periods !== null) {
  assert.equal(checked.value.observation.analysis.summary.periodMetrics.length,periods);
  assert.equal(checked.value.observation.analysis.episodes[0].periodKeys.length,periods);
  assert.equal(checked.value.observation.analysis.findings[0].periodKeys.length,periods);
}
assert.equal(checked.value.observation.focusValue, null);
const before = JSON.stringify(body);
const source = createTeacherObservationSource(async () => new globalThis.Response(raw, { status: 200, headers: { "Content-Type": "application/json" } }));
const result = await source.readStudent({ facilityId: body.period.facilityId, serviceDate: body.period.serviceDate, studentId: body.student.studentId }, new globalThis.AbortController().signal);
assert.equal(result.status, "available");assert.equal(result.observation.analysis.episodes.length, episodes);
assert.deepEqual(result.observation.analysis.summary, body.observation.analysis.summary);assert.deepEqual(result.observation.recent, body.observation.recent);
assert.equal(JSON.stringify(body), before);process.stdout.write(JSON.stringify({ status: result.status, episodes, utf8Bytes: Buffer.byteLength(raw), recent: result.observation.recent.status }) + "\n");
