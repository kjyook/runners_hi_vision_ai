import test from "node:test";
import assert from "node:assert/strict";
import { inspectStudyStorage } from "./study-storage-status.ts";
test("persistence denied/unsupported and estimate failures are visible rather than a successful memory fallback", async () => {
  assert.deepEqual(await inspectStudyStorage({ persist: async () => false, estimate: async () => ({ usage: 5, quota: 10 }) }),
    { persistence: "denied", estimate: "available", usageBytes: 5, quotaBytes: 10 });
  assert.deepEqual(await inspectStudyStorage({}), { persistence: "unsupported", estimate: "unsupported", usageBytes: null, quotaBytes: null });
  assert.deepEqual(await inspectStudyStorage({ persist: async () => { throw Error(); }, estimate: async () => ({ usage: -1, quota: 10 }) }),
    { persistence: "failed", estimate: "failed", usageBytes: null, quotaBytes: null });
});
