import { realpath, mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createIdentityFixture, createSessionFixture, createServerAccessContext, serviceFixtureNow } from "@runners-high/contracts";
import { StudySessionService } from "../../dist/study/service.js";
import { SqliteStudySessionRepository } from "../../dist/study/sqlite-repository.js";

export const query = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a", clientInstanceId: "tab-a" };
export function command(overrides = {}) {
  return { ...query, schemaVersion: 1, commandId: "command-a", kind: "start", expectedRevision: 0, sessionId: null, ...overrides };
}
/** Fictional identities only; SQLite and HTTP/disk in callers are real. */
export async function studyHarness(t) {
  const directory = await mkdtemp(join(await realpath(tmpdir()), "study-session-"));
  const repository = new SqliteStudySessionRepository({ filename: join(directory, "study.sqlite") });
  t.after(async () => { repository.close(); await rm(directory, { recursive: true, force: true }); });
  const state = { now: serviceFixtureNow, directory: createIdentityFixture(), authCalls: 0,
    session: createSessionFixture(), deviceAllowed: true, resolveHook: null, deviceHook: null, transactionHook: null };
  const ports = {
    clock: { now: () => state.now },
    access: { resolve: async (credential, at) => {
      state.authCalls += 1;
      const session = credential === "student" ? state.session : credential === "foreign" ? createSessionFixture("student-account-b")
        : credential === "teacher" ? createSessionFixture("teacher-account-a") : null;
      const context = createServerAccessContext({ directory: state.directory, session }, at);
      if (state.resolveHook) await state.resolveHook(state.authCalls);
      return context.ok ? context.value : null;
    } },
    devices: { authorize: async (request) => {
      if (state.deviceHook) await state.deviceHook(request);
      return state.deviceAllowed ? { status: "verified", binding: { ...request } } : { status: "denied" };
    } },
    repository: { transaction: (fn) => {
      if (state.transactionHook) state.transactionHook();
      return repository.transaction(fn);
    } },
  };
  const service = new StudySessionService(ports);
  return { repository, directory, state, ports, service, start: (c = command()) => service.command(c, "student") };
}
