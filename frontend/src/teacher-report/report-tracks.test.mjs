import assert from "node:assert/strict";
import test from "node:test";
import { observationTracks } from "./report-tracks.ts";

const segment = (index, status = "unknown", photo = false) => ({ index, status, photo });
test("Trim empty edges and keep internal gaps, original indices and unmodified photo targets", () => {
  const day = [
    segment(0), segment(1, "unknown", true), segment(2), segment(3, "normal"),
    segment(4), segment(5, "inactive"), segment(6), segment(7, "inactive"),
    {...segment(8), observations:["phone_interaction_observed"]}, segment(9, "attention"), segment(10),
  ];
  const tracks = observationTracks(day);
  assert.deepEqual(tracks.map(row => row.map(s => s.index)), [[1, 2, 3], [8, 9]]);
  assert.equal(tracks[1][0], day[8]);
  assert.equal(day.length, 11);
});

test("Reconnection without inactive status stays on the same timeline", () => {
  const day = [segment(0, "unknown", true), segment(1), segment(2, "unknown", true)];
  assert.deepEqual(observationTracks(day), [day]);
});

test("Never invent a study period in an empty or unobserved day", () => {
  assert.deepEqual(observationTracks([]), []);
  assert.deepEqual(observationTracks([segment(0), segment(1, "inactive")]), []);
});
