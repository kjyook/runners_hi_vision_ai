import test from "node:test";
import assert from "node:assert/strict";
import { planReportTrigger } from "../dist/reports/schedule.js";

const schedule = (serviceDate = "2026-11-03") => {
  const first = new Date(`${serviceDate}T22:00:00.000+09:00`).toISOString();
  return { period: { facilityId: "facility-a", serviceDate, start: new Date(`${serviceDate}T08:00:00.000+09:00`).toISOString(),
    end: first, timezone: "Asia/Seoul", dayPolicyVersion: "explicit-test-day-v1" },
    firstDataCutoff: first, supplementDataCutoff: new Date(Date.parse(first) + 4 * 3600000).toISOString() };
};

test("22:00 and following-day02:00 triggers retain the original operating day and exact boundary", () => {
  const input = schedule();
  assert.equal(planReportTrigger(input, "first_22", "2026-11-03T12:59:59.999Z").status, "not_due");
  const first = planReportTrigger(input, "first_22", "2026-11-03T13:00:00.000Z");
  assert.equal(first.status, "due"); assert.equal(first.dataCutoff, "2026-11-03T13:00:00.000Z");
  assert.equal(planReportTrigger(input, "supplement_02", "2026-11-03T16:59:59.999Z").status, "not_due");
  const next = planReportTrigger(input, "supplement_02", "2026-11-03T17:00:00.000Z");
  assert.equal(next.status, "due"); assert.equal(next.period.serviceDate, "2026-11-03");
  assert.equal(next.period.end, first.period.end); assert.equal(next.dataCutoff, "2026-11-03T17:00:00.000Z");
});

test("late execution and retry never advance cutoff or create an after02 correction slot", () => {
  const input = schedule();
  for (const slot of ["first_22", "supplement_02"]) {
    const onTime = planReportTrigger(input, slot, input.supplementDataCutoff);
    const retried = planReportTrigger(input, slot, "2026-11-04T00:00:00.000Z");
    assert.equal(retried.status, "due"); assert.equal(retried.dataCutoff, onTime.dataCutoff);
    assert.equal(retried.scheduledAt, onTime.scheduledAt); assert.deepEqual(retried.period, onTime.period);
  }
  assert.equal(planReportTrigger(input, "correction_09", "2026-11-04T00:00:00.000Z").status, "invalid_configuration");
});

test("year and leap-day transitions follow KST rather than the host timezone", () => {
  for (const [day, expected] of [["2026-12-31", "2026-12-31T17:00:00.000Z"], ["2028-02-29", "2028-02-29T17:00:00.000Z"]]) {
    const input = schedule(day); const result = planReportTrigger(input, "supplement_02", expected);
    assert.equal(result.status, "due"); assert.equal(result.scheduledAt, expected); assert.equal(result.period.serviceDate, day);
  }
});

test("cutoffs are required explicit policy and must permit full-day facts without future receipts", () => {
  for (const changes of [{ firstDataCutoff: null }, { firstDataCutoff: "2026-11-03T12:59:00.000Z" },
    { firstDataCutoff: "2026-11-03T13:01:00.000Z" }, { supplementDataCutoff: "2026-11-03T12:00:00.000Z" },
    { supplementDataCutoff: "2026-11-03T17:01:00.000Z" }]) {
    assert.equal(planReportTrigger({ ...schedule(), ...changes }, "first_22", "2026-11-03T13:00:00.000Z").status, "invalid_configuration");
  }
  const invalid = schedule(); invalid.period.serviceDate = "2026-02-30";
  assert.equal(planReportTrigger(invalid, "first_22", "2026-11-03T13:00:00.000Z").status, "invalid_configuration");
  const explicit = schedule(); explicit.period.end = "2026-11-03T12:00:00.000Z";
  explicit.firstDataCutoff = "2026-11-03T12:30:00.000Z";
  assert.equal(planReportTrigger(explicit, "first_22", "2026-11-03T13:00:00.000Z").dataCutoff, explicit.firstDataCutoff);
});
