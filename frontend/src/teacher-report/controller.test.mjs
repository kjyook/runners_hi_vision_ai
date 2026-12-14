import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { TeacherReportController } from "./controller.ts";
import { createConfirmationAssignment } from "./confirmation-access.ts";

const day = { facilityId: "facility-a", serviceDate: "2026-11-03" };
const student = { status: "available", studentId: "student-a", reportId: "report-a", revision: 1 };
const supplement = { ...student, revision: 2 };
const pointer = { evidenceId: "photo-a", contentHash: "content-a" };
const envelope = (row, scope = "student") => ({
  status: "available",
  report: {
    ...day, scope, revision: row.revision, facilityReportId: "facility-report-a",
    students: [row],
    reports: [{
      reportId: row.reportId, revision: row.revision, facts: { studentId: row.studentId, period: day },
      evidenceRefs: [pointer],
    }],
  },
});
const receipt = (target) => ({
  status: "confirmed", confirmation: { target, confirmedAt: "2026-11-03T14:00:00.000Z" },
});

function setup(overrides = {}, checkAssignment = async () => true, cancelAssignment = () => {}) {
  const controller = new TeacherReportController({
    readDay: async () => envelope(student, "assigned_students"),
    readStudent: async () => envelope(student),
    readConfirmation: async () => ({ status: "unconfirmed" }),
    confirm: async (target) => receipt(target),
    ...overrides,
  }, { check: checkAssignment, cancel: cancelAssignment });
  return { controller, current: () => controller.snapshot().detail };
}

test("opens an exact student revision and removes unrelated evidence", async () => {
  const { controller, current } = setup({
    readStudent: async (target) => {
      assert.deepEqual(target, { ...day, studentId: student.studentId, reportId: student.reportId, revision: 1 });
      const response = envelope(student);
      const available = { ...pointer, reportId: student.reportId, reportRevision: 1, status: "available" };
      response.report.evidenceAvailability = [available, { ...available, reportRevision: 2 }, { ...available, contentHash: "bad" }];
      return response;
    },
  });
  await controller.openDay(day);
  await controller.openStudent(student);
  assert.equal(current().value.confirmation.status, "unconfirmed");
  assert.deepEqual(current().value.evidence.map((row) => row.status), ["available"]);
});

test("preserves a selected photo when another hash for its identifier hits the selection limit", async () => {
  const limited = { ...pointer, contentHash: "content-b" };
  const { controller, current } = setup({
    readStudent: async () => {
      const response = envelope(student);
      const binding = { reportId: student.reportId, reportRevision: 1 };
      response.report.reports[0].evidenceRefs.push(limited);
      response.report.evidenceAvailability = [
        { ...pointer, ...binding, status: "available" },
        { ...limited, ...binding, status: "unavailable" },
      ];
      response.report.evidenceSelections = [{
        studentId: student.studentId, reportId: student.reportId, revision: 1,
        issues: [{ evidenceId: pointer.evidenceId, reason: "selection_limit" }],
      }];
      return response;
    },
  });
  await controller.openDay(day);
  await controller.openStudent(student);
  assert.deepEqual(current().value.evidence.map(({ contentHash, status }) => [contentHash, status]),
    [[pointer.contentHash, "available"], [limited.contentHash, "unavailable"]]);
});

test("rejects an unexpected revision, excess student scope and unauthorized selection", async () => {
  let calls = 0;
  const { controller, current } = setup({
    readStudent: async () => { calls++; return envelope(supplement); },
  });
  await controller.openDay(day);
  await controller.openStudent({ ...student, studentId: "other" });
  assert.equal(calls, 0);
  await controller.openStudent(student);
  assert.equal(current().status, "retryable_error");
  const invalidScope = setup({ readStudent: async () => envelope(student, "assigned_students") });
  await invalidScope.controller.openDay(day);
  await invalidScope.controller.openStudent(student);
  assert.equal(invalidScope.current().status, "retryable_error");
});

test("sends one confirmation on repeated clicks and rejects a receipt for a different revision", async () => {
  let calls = 0;
  let finish;
  const { controller, current } = setup({
    confirm: (target) => {
      assert.deepEqual(target, { facilityId: day.facilityId, studentId: student.studentId, reportId: student.reportId, revision: 1 });
      calls++;
      return new Promise((resolve) => { finish = resolve; });
    },
  });
  await controller.openDay(day);
  await controller.openStudent(student);
  const save = controller.confirm();
  await controller.confirm();
  assert.equal(calls, 1);
  finish(receipt({ facilityId: day.facilityId, ...supplement }));
  await save;
  assert.equal(current().value.confirmation.status, "save_failed");
});

test("a late save cannot confirm a new revision even if the source ignores abort", async () => {
  let selected = student;
  let finish;
  let saveSignal;
  const { controller, current } = setup({
    readDay: async () => envelope(selected, "facility"),
    readStudent: async () => envelope(selected),
    confirm: (target, signal) => {
      saveSignal = signal;
      return new Promise((resolve) => { finish = () => resolve(receipt(target)); });
    },
  });
  await controller.openDay(day);
  await controller.openStudent(student);
  const save = controller.confirm();
  selected = supplement;
  await controller.openDay(day);
  await controller.openStudent(supplement);
  assert.equal(saveSignal.aborted, true);
  finish();
  await save;
  assert.equal(current().value.target.revision, 2);
  assert.equal(current().value.confirmation.status, "unconfirmed");
});

test("does not send a confirmation if a synchronous subscriber changes the day", async () => {
  let calls = 0;
  const { controller, current } = setup({
    confirm: async (target) => { calls++; return receipt(target); },
  });
  await controller.openDay(day);
  await controller.openStudent(student);
  const unsubscribe = controller.subscribe(() => {
    if (current().status === "ready" && current().value.confirmation.status === "saving") {
      void controller.openDay(day);
    }
  });
  await controller.confirm();
  unsubscribe();
  assert.equal(calls, 0);
  assert.equal(current().status, "idle");
});

test("day, student and rechecked read denials expose no report", async () => {
  const deniedDay = setup({ readDay: async () => ({ status: "forbidden" }) });
  await deniedDay.controller.openDay(day);
  assert.deepEqual(deniedDay.controller.snapshot(), { day: { status: "forbidden" }, detail: { status: "idle" } });
  const deniedStudent = setup({ readStudent: async () => ({ status: "forbidden" }) });
  await deniedStudent.controller.openDay(day);
  await deniedStudent.controller.openStudent(student);
  assert.deepEqual(deniedStudent.controller.snapshot(), { day: { status: "forbidden" }, detail: { status: "idle" } });
  let exactReads = 0;
  const deniedSave = setup({
    confirm: async () => ({ status: "forbidden" }),
    readStudent: async () => ++exactReads === 1 ? envelope(student) : { status: "forbidden" },
  });
  await deniedSave.controller.openDay(day);
  await deniedSave.controller.openStudent(student);
  await deniedSave.controller.confirm();
  assert.equal(exactReads, 2);
  assert.deepEqual(deniedSave.controller.snapshot(), { day: { status: "forbidden" }, detail: { status: "idle" } });
});

test("write denial checks the same revision and fresh assignment while keeping readable evidence", async () => {
  const reads = [];
  const assignments = [];
  let saves = 0;
  let invalidated = false;
  const { controller, current } = setup({
    readDay: async () => envelope(student, "facility"),
    readStudent: async (target) => {
      if (reads.length) assert.equal(invalidated, true);
      reads.push(target);
      const response = envelope(student);
      response.report.evidenceAvailability = [{ ...pointer, reportId: student.reportId, reportRevision: 1, status: "available" }];
      return response;
    },
    confirm: async () => { saves++; return { status: "forbidden" }; },
  }, async (target, context) => {
    assignments.push({ target, ...context });
    return !context.fresh;
  }, () => { invalidated = true; });
  await controller.openDay(day);
  await controller.openStudent(student);
  assert.equal(current().value.confirmationAccess, "allowed");
  await controller.confirm();
  assert.equal(controller.snapshot().day.status, "ready");
  assert.equal(current().value.confirmation.status, "unconfirmed");
  assert.equal(current().value.confirmationAccess, "read_only");
  assert.equal(current().value.evidence[0].status, "available");
  assert.deepEqual(reads, [current().value.target, current().value.target]);
  assert.deepEqual(assignments, [
    { target: current().value.target, scope: "facility", fresh: false },
    { target: current().value.target, scope: "facility", fresh: true },
  ]);
  await controller.confirm();
  assert.equal(saves, 1);
});

test("an unavailable assignment keeps the exact revision readable without sending a write", async () => {
  let saves = 0;
  const { controller, current } = setup({
    confirm: async () => { saves++; return { status: "forbidden" }; },
  }, async () => { throw Error("roster unavailable"); });
  await controller.openDay(day);
  await controller.openStudent(student);
  await controller.confirm();
  assert.equal(saves, 0);
  assert.equal(current().value.confirmation.status, "unconfirmed");
  assert.equal(current().value.confirmationAccess, "read_only");
});

test("late assignment and write-denial rechecks cannot alter another revision", async () => {
  let selected = student;
  let finishAssignment;
  let finishRecheck;
  let exactReads = 0;
  let recheckSignal;
  const { controller, current } = setup({
    readDay: async () => envelope(selected, "facility"),
    readStudent: async (target, signal) => {
      if (target.revision === 1 && ++exactReads === 3) {
        recheckSignal = signal;
        return new Promise((resolve) => { finishRecheck = resolve; });
      }
      return envelope(target.revision === 1 ? student : supplement);
    },
    confirm: async () => ({ status: "forbidden" }),
  }, async ({ revision }) => revision === 2 ? false : exactReads === 1
    ? new Promise((resolve) => { finishAssignment = resolve; }) : true);
  await controller.openDay(day);
  const firstOpen = controller.openStudent(student);
  await setImmediate();
  selected = supplement;
  await controller.openDay(day);
  await controller.openStudent(supplement);
  finishAssignment(true);
  await firstOpen;
  assert.equal(current().value.confirmationAccess, "read_only");
  assert.equal(current().value.target.revision, 2);

  selected = student;
  await controller.openDay(day);
  await controller.openStudent(student);
  const denied = controller.confirm();
  await setImmediate();
  selected = supplement;
  await controller.openDay(day);
  await controller.openStudent(supplement);
  assert.equal(recheckSignal.aborted, true);
  finishRecheck({ status: "forbidden" });
  await denied;
  assert.equal(current().value.target.revision, 2);
  assert.equal(current().value.confirmation.status, "unconfirmed");
  assert.equal(current().value.confirmationAccess, "read_only");
});

test("uses selected facility roles and shares a roster lookup only when needed", async () => {
  const admin = { role: "facility_admin", facilityId: day.facilityId };
  const teacher = { role: "teacher", facilityId: day.facilityId };
  const target = { ...day, ...student };
  const signal = new globalThis.AbortController().signal;
  const assignedScope = { scope: "assigned_students", fresh: false };
  const facilityScope = { scope: "facility", fresh: false };
  const reads = [];
  const roster = { load: (facilityId, includeManaged, lookupSignal) => new Promise((resolve) => {
    reads.push({ facilityId, includeManaged, lookupSignal, resolve });
  }) };
  const check = (memberships) => createConfirmationAssignment({ accountId: "account", memberships }, day.facilityId, roster);
  assert.equal(await check([admin, { ...teacher, facilityId: "elsewhere" }]).check(target, facilityScope, signal), false);
  assert.equal(await check([teacher, { ...admin, facilityId: "elsewhere" }]).check(target, assignedScope, signal), true);
  assert.equal(reads.length, 0);

  const mixed = check([teacher, admin]);
  const old = mixed.check(target, facilityScope, signal);
  const unassigned = mixed.check({ ...target, studentId: "other" }, facilityScope, signal);
  assert.equal(reads.length, 1);
  assert.equal(reads[0].facilityId, day.facilityId);
  assert.equal(reads[0].includeManaged, false);
  const fresh = mixed.check(target, { ...facilityScope, fresh: true }, signal);
  assert.equal(reads.length, 2);
  assert.equal(reads[0].lookupSignal.aborted, true);
  const reply = (teacherAccountIds) => ({ roster: { students: [{ studentId: target.studentId, teacherAccountIds }] } });
  reads[0].resolve(reply(["account"]));
  assert.deepEqual(await Promise.all([old, unassigned]), [false, false]);
  reads[1].resolve(reply(["account"]));
  assert.equal(await fresh, true);
  assert.equal(await mixed.check(target, facilityScope, signal), true);
  assert.equal(await mixed.check({ ...target, studentId: "other" }, facilityScope, signal), false);
  assert.equal(reads.length, 2);
  mixed.cancel();
  assert.equal(reads[1].lookupSignal.aborted, true);
});

test("read and write failures retry their respective operation", async () => {
  let reads = 0;
  let saves = 0;
  const { controller, current } = setup({
    readConfirmation: async () => {
      reads++;
      if (reads === 1) throw Error("transport");
      return { status: "unconfirmed" };
    },
    confirm: async (target) => ++saves === 1 ? { status: "retryable_error" } : receipt(target),
  });
  await controller.openDay(day);
  await controller.openStudent(student);
  assert.equal(current().value.confirmation.status, "read_failed");
  await controller.confirm();
  assert.equal(saves, 0);
  await controller.retryConfirmation();
  assert.equal(current().value.confirmation.status, "unconfirmed");
  await controller.confirm();
  assert.equal(current().value.confirmation.status, "save_failed");
  await controller.confirm();
  assert.equal(current().value.confirmation.status, "confirmed");
});


test("reset removes rendered content and ignores a pending confirmation lookup", async () => {
  let finish;
  let readSignal;
  let started;
  const reading = new Promise((resolve) => { started = resolve; });
  const { controller, current } = setup({
    readConfirmation: (_target, signal) => {
      readSignal = signal;
      started();
      return new Promise((resolve) => { finish = resolve; });
    },
  });
  await controller.openDay(day);
  const open = controller.openStudent(student);
  await reading;
  assert.equal(current().value.confirmation.status, "loading");
  controller.reset();
  assert.equal(readSignal.aborted, true);
  finish({ status: "unconfirmed" });
  await open;
  assert.deepEqual(controller.snapshot(), { day: { status: "idle" }, detail: { status: "idle" } });
});

test("a current assignment loss clears an open report and aborts its pending confirmation", async () => {
  let revoked = false;
  let confirmSignal;
  let finish;
  const { controller } = setup({
    readDay: async () => {
      const response = envelope(student, "assigned_students");
      if (revoked) response.report.students = [];
      return response;
    },
    confirm: (target, signal) => {
      confirmSignal = signal;
      return new Promise((resolve) => { finish = () => resolve(receipt(target)); });
    },
  });
  await controller.openDay(day);
  await controller.openStudent(student);
  const saving = controller.confirm();
  revoked = true;
  await controller.revalidate();
  assert.equal(confirmSignal.aborted, true);
  finish();
  await saving;
  assert.deepEqual(controller.snapshot(), { day: { status: "forbidden" }, detail: { status: "idle" } });
});

test("a photo that expires during confirmation stays unavailable after the receipt arrives", async () => {
  let photoStatus = "available";
  let finish;
  const withEvidence = (scope) => {
    const response = envelope(student, scope);
    response.report.evidenceAvailability = [{ ...pointer, reportId: student.reportId, reportRevision: 1, status: photoStatus }];
    return response;
  };
  const { controller, current } = setup({
    readDay: async () => withEvidence("assigned_students"),
    readStudent: async () => withEvidence("student"),
    confirm: (target) => new Promise((resolve) => { finish = () => resolve(receipt(target)); }),
  });
  await controller.openDay(day);
  await controller.openStudent(student);
  const saving = controller.confirm();
  photoStatus = "unavailable";
  await controller.revalidate();
  finish();
  await saving;
  assert.equal(current().value.evidence[0].status, "unavailable");
  assert.equal(current().value.confirmation.status, "confirmed");
});

test("a late access check cannot reopen or deny a new facility selection", async () => {
  let finish;
  let checkSignal;
  const { controller } = setup({
    readDay: async (target, signal) => {
      if (target.revision === undefined) return envelope(student, "assigned_students");
      checkSignal = signal;
      return new Promise((resolve) => { finish = resolve; });
    },
  });
  await controller.openDay(day);
  const check = controller.revalidate();
  controller.reset();
  assert.equal(checkSignal.aborted, true);
  finish({ status: "forbidden" });
  await check;
  assert.deepEqual(controller.snapshot(), { day: { status: "idle" }, detail: { status: "idle" } });
});
