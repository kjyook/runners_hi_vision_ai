import type { LoginSessionView } from "@runners-high/contracts";
import { createRosterTransport, type RosterTransport } from "../roster/transport.ts";
import type { DayReport, StudentTarget } from "./contract.ts";

export type CheckConfirmationAssignment = (target: StudentTarget,
  context: { scope: DayReport["scope"]; fresh: boolean }, signal: AbortSignal) => Promise<boolean>;
export type ConfirmationAssignment = { check: CheckConfirmationAssignment; cancel: () => void };

const snapshotReuseMs = 5_000;

export function createConfirmationAssignment(
  session: Pick<LoginSessionView, "accountId" | "memberships">,
  facilityId: string,
  roster: Pick<RosterTransport, "load"> = createRosterTransport(),
): ConfirmationAssignment {
  const memberships = session.memberships.filter((member) => member.facilityId === facilityId);
  const teacher = memberships.some((member) => member.role === "teacher");
  const admin = memberships.some((member) => member.role === "facility_admin");
  let current: {
    request: AbortController;
    startedAt: number;
    students: Promise<ReadonlySet<string>>;
    pending: boolean;
  } | undefined;

  const cancel = () => {
    current?.request.abort();
    current = undefined;
  };

  return {
    cancel,
    async check(target, { scope, fresh }, signal) {
      if (!teacher || target.facilityId !== facilityId || signal.aborted) return false;
      if (!fresh && !admin && scope === "assigned_students") return true;
      if (fresh || (current && !current.pending && performance.now() - current.startedAt >= snapshotReuseMs)) cancel();
      if (!current) {
        const request = new AbortController();
        const startedAt = performance.now();
        const students = roster.load(facilityId, false, request.signal).then(({ roster: snapshot }) =>
          new Set(snapshot.students.filter((student) => student.teacherAccountIds.includes(session.accountId))
            .map((student) => student.studentId)));
        const lookup = { request, startedAt, students, pending: true };
        current = lookup;
        void students.then(() => { lookup.pending = false; }, () => { if (current === lookup) cancel(); });
      }
      const lookup = current;
      const students = await lookup.students;
      return current === lookup && !signal.aborted && students.has(target.studentId);
    },
  };
}
