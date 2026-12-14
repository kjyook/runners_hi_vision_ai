import { test } from "node:test";
import assert from "node:assert/strict";
import { legacyLocalPhotoReferences, reportLocalPhotoReferences, selectLocalPhotoReferences } from "./local-photo-references.ts";

const day = "2026-11-20";
const period = { start: day + "T00:00:00.000Z" };
const candidate = (suffix, minute, reason, episodeKey = suffix) => ({
  evidenceId: "photo-" + suffix,
  captureId: "capture-" + suffix,
  contentHash: "a".repeat(64),
  mimeType: "image/jpeg",
  byteSize: 42,
  capturedAt: day + "T00:" + minute + ":00.000Z",
  reason,
  episodeKey,
});

test("picks at most three references across episodes with diverse reasons and times", () => {
  const phone = "phone_interaction_observed";
  const rest = "desk_resting_observed";
  const photos = [
    candidate("a", "01", phone, "phone-episode"),
    candidate("duplicate", "16", phone, "phone-episode"),
    candidate("b", "03", phone),
    candidate("c", "18", rest),
    candidate("d", "33", phone),
  ];
  const first = selectLocalPhotoReferences(photos, period.start);
  assert.deepEqual(first.map(ref => ref.evidenceId), ["photo-a", "photo-c", "photo-d"]);
  assert.deepEqual(selectLocalPhotoReferences([...photos].reverse(), period.start), first);
  assert.deepEqual(Object.keys(first[0]).sort(), ["capturedAt", "evidenceId", "reason"]);
});

test("a report exposes only its frozen references and omits local filesystem fields", () => {
  const source = { sourceKind: "interval-v1", candidates: [
    { ...candidate("good", "01", "phone_interaction_observed"), fileName: "hidden.jpg" },
    { ...candidate("bad", "02", "phone_interaction_observed"), evidenceId: "file:///Users/student/hidden.jpg" },
  ] };
  const ignored = { sourceKind: "unrelated", candidates: [candidate("ignored", "03", "desk_resting_observed")] };
  const build = (selected, sourceKind = "interval-v1") => ({
    header: { period }, document: { sourceKind, sourceManifest: { selected } },
  });
  assert.deepEqual(reportLocalPhotoReferences(build([source,ignored])), [{
    evidenceId: "photo-good", capturedAt: day + "T00:01:00.000Z", reason: "phone_interaction_observed",
  }]);
  assert.deepEqual(reportLocalPhotoReferences(build([source], "mixed-unsupported-v1")), []);
  assert.deepEqual(reportLocalPhotoReferences(build([])), []);
});

test("recorded legacy pointers can be shown without an image URL", () => {
  const result = legacyLocalPhotoReferences([
    { evidenceId: "historic-1" }, { evidenceId: "historic-1" }, { evidenceId: "file:///Users/student/hidden.jpg" },
    { evidenceId: "historic-2" }, { evidenceId: "historic-3" }, { evidenceId: "historic-4" },
  ]);
  assert.deepEqual(result.map(item => item.evidenceId), ["historic-1", "historic-2", "historic-3"]);
});
