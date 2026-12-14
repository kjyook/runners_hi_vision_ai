import test from "node:test";
import assert from "node:assert/strict";
import contracts from "../dist/index.js";

const { validateReportConfirmation, validateReportConfirmationTarget } = contracts;
const target = { facilityId: "facility-a", studentId: "student-a", reportId: "report-a", revision: 2 };
const confirmation = {
  schemaVersion: 1,
  confirmationId: "confirmation-a",
  target,
  confirmedByAccountId: "teacher-a",
  confirmedAt: "2026-11-07T00:00:00.123Z",
};

test("preserves and detaches the exact report revision, account, and server instant", () => {
  const checked = validateReportConfirmation(confirmation);
  assert.deepEqual(checked, { ok: true, value: confirmation });
  assert.notEqual(checked.value.target, target);
  assert.equal(validateReportConfirmationTarget({ ...target, revision: Number.MAX_SAFE_INTEGER }).ok, true);
});

test("rejects absent or extra scope, forged attribution, and invalid revisions", () => {
  const withoutFacility = { studentId: target.studentId, reportId: target.reportId, revision: target.revision };
  for (const bad of [withoutFacility, { ...target, studentId: "../student-a" }, { ...target, reportId: "" },
    { ...target, confirmedByAccountId: "teacher-a" },
    ...[0, -1, 1.1, Infinity, Number.MAX_SAFE_INTEGER + 1, "2"].map((revision) => ({ ...target, revision }))]) {
    assert.equal(validateReportConfirmationTarget(bad).ok, false);
  }
  for (const bad of [{ ...confirmation, role: "teacher" }, { ...confirmation, schemaVersion: 2 },
    { ...confirmation, confirmedByAccountId: "" }, { ...confirmation, confirmationId: null },
    { ...confirmation, confirmedAt: "2026-11-07T09:00:00.123+09:00" },
    { ...confirmation, confirmedAt: "2026-02-30T00:00:00.123Z" }]) {
    assert.equal(validateReportConfirmation(bad).ok, false);
  }
});

test("rejects changing student and server time accessors without invoking them", () => {
  let studentReads = 0;
  const changingTarget = {
    ...target,
    get studentId() { return ++studentReads === 1 ? "student-a" : "../invalid"; },
  };
  assert.equal(validateReportConfirmationTarget(changingTarget).ok, false);
  assert.equal(validateReportConfirmation({ ...confirmation, target: changingTarget }).ok, false);
  assert.equal(studentReads, 0);

  let timeReads = 0;
  const changingConfirmation = {
    ...confirmation,
    get confirmedAt() { return ++timeReads === 1 ? confirmation.confirmedAt : "invalid-time"; },
  };
  assert.equal(validateReportConfirmation(changingConfirmation).ok, false);
  assert.equal(timeReads, 0);
});

test("rejects symbol keys and non-enumerable properties on the record and its target", () => {
  const symbol = Symbol("private");
  const hidden = (value) => Object.defineProperty({ ...value }, "private", { value: true });
  const concealed = (value, key) => Object.defineProperty({ ...value }, key, { enumerable: false });
  for (const bad of [{ ...target, [symbol]: true }, hidden(target), concealed(target, "studentId")]) {
    assert.equal(validateReportConfirmationTarget(bad).ok, false);
    assert.equal(validateReportConfirmation({ ...confirmation, target: bad }).ok, false);
  }
  for (const bad of [{ ...confirmation, [symbol]: true }, hidden(confirmation), concealed(confirmation, "confirmedAt")]) {
    assert.equal(validateReportConfirmation(bad).ok, false);
  }
});
