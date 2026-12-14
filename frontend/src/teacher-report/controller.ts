import type {
  ConfirmationResponse, ConfirmationTarget, DayReport, DayTarget, EvidenceAvailability, ReadFailure,
  StudentRow, StudentTarget, TeacherReportSource, TeacherStudentReport,
} from "./contract.ts";
import type { ConfirmationAssignment } from "./confirmation-access.ts";

type Load<T> = { status: "idle" | "loading" | ReadFailure } | { status: "ready"; value: T };
type Confirmation =
  | ConfirmationResponse
  | { status: "loading" | "saving" }
  | { status: "read_failed" | "save_failed" };
type ConfirmationAccess = "unchecked" | "allowed" | "read_only" | "denied";
type Detail = {
  target: StudentTarget;
  document: TeacherStudentReport;
  evidence: readonly EvidenceAvailability[] | undefined;
  confirmation: Confirmation;
  confirmationAccess: ConfirmationAccess;
};
type State = { day: Load<DayReport>; detail: Load<Detail> };

function sameDay(a: DayTarget, b: DayTarget) {
  return a.facilityId === b.facilityId && a.serviceDate === b.serviceDate;
}

function sameReport(a: Pick<StudentTarget, "reportId" | "revision">, b: Pick<StudentTarget, "reportId" | "revision">) {
  return a.reportId === b.reportId && a.revision === b.revision;
}

function confirmationTarget({ facilityId, studentId, reportId, revision }: StudentTarget): ConfirmationTarget {
  return { facilityId, studentId, reportId, revision };
}

function selectedEvidence(report: DayReport, target: StudentTarget, document: TeacherStudentReport) {
  // Availability is scoped to the exact reference; historical selection issues identify only the public ID.
  return report.evidenceAvailability?.filter((item) => item.reportId === target.reportId
    && item.reportRevision === target.revision
    && document.evidenceRefs.some((ref) => ref.evidenceId === item.evidenceId && ref.contentHash === item.contentHash));
}

function sameVisibleRoster(current: DayReport, checked: DayReport) {
  const studentIds = new Set(checked.students.map(({ studentId }) => studentId));
  return current.students.length === studentIds.size && current.students.every(({ studentId }) => studentIds.has(studentId));
}

export class TeacherReportController {
  private state: State = { day: { status: "idle" }, detail: { status: "idle" } };
  private readonly listeners = new Set<() => void>();
  private request: AbortController | undefined;
  private accessCheck: AbortController | undefined;

  constructor(private readonly source: TeacherReportSource, private readonly assignment: ConfirmationAssignment) {}

  snapshot = () => this.state;

  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  cancel = () => {
    this.request?.abort();
    this.request = undefined;
    this.accessCheck?.abort();
    this.accessCheck = undefined;
  };

  reset = () => {
    this.cancel();
    this.assignment.cancel();
    this.publish({ day: { status: "idle" }, detail: { status: "idle" } });
  };

  private deny() {
    this.cancel();
    this.assignment.cancel();
    this.publish({ day: { status: "forbidden" }, detail: { status: "idle" } });
  }

  denyStudent = (target: StudentTarget) => {
    const detail = this.state.detail;
    if (detail.status === "ready" && sameDay(detail.value.target, target)
      && detail.value.target.studentId === target.studentId && sameReport(detail.value.target, target)) this.deny();
  };

  // Read the open revision again so an assignment change also invalidates an already displayed report.
  async revalidate() {
    const { day } = this.state;
    if (day.status !== "ready" || this.accessCheck) return;
    const { facilityId, serviceDate, revision } = day.value;
    const check = new AbortController();
    this.accessCheck = check;
    const isCurrent = () => this.accessCheck === check && !check.signal.aborted && this.state.day === day;
    const clear = (status: ReadFailure) => {
      this.cancel();
      this.assignment.cancel();
      this.publish({ day: { status }, detail: { status: "idle" } });
    };
    try {
      const response = await this.source.readDay({ facilityId, serviceDate, revision }, check.signal);
      if (!isCurrent()) return;
      if (response.status !== "available") {
        clear(response.status);
        return;
      }
      const report = response.report;
      if (!sameDay(report, day.value) || (report.facilityReportId !== day.value.facilityReportId || report.revision !== revision)) {
        clear("retryable_error");
        return;
      }
      if (report.scope !== day.value.scope || !sameVisibleRoster(day.value, report)) {
        clear("forbidden");
        return;
      }
      const { detail } = this.state;
      if (detail.status === "ready") {
        const { target, document } = detail.value;
        const evidence = selectedEvidence(report, target, document);
        if (JSON.stringify(evidence) !== JSON.stringify(detail.value.evidence)) {
          this.publish({ detail: { status: "ready", value: { ...detail.value, evidence } } });
        }
      }
    } catch {
      if (isCurrent()) clear("retryable_error");
    } finally {
      if (this.accessCheck === check) this.accessCheck = undefined;
    }
  }

  private publish(update: Partial<State>) {
    this.state = { ...this.state, ...update };
    this.listeners.forEach((listener) => listener());
  }

  private begin() {
    this.cancel();
    const request = new AbortController();
    this.request = request;
    return request;
  }

  private isCurrent(request: AbortController) {
    return this.request === request && !request.signal.aborted;
  }

  async openDay(target: DayTarget & { revision?: number; facilityReportId?: string }) {
    const request = this.begin();
    this.publish({ day: { status: "loading" }, detail: { status: "idle" } });
    if (!this.isCurrent(request)) return;
    const { facilityId, serviceDate, revision, facilityReportId } = target;
    try {
      const response = await this.source.readDay(
        revision === undefined ? { facilityId, serviceDate } : { facilityId, serviceDate, revision },
        request.signal,
      );
      if (!this.isCurrent(request)) return;
      if (response.status !== "available") {
        if (response.status === "forbidden") this.deny();
        else this.publish({ day: { status: response.status } });
        return;
      }
      const report = response.report;
      const valid = sameDay(report, target) && report.scope !== "student"
        && (revision === undefined || report.revision === revision)
        && (facilityReportId === undefined || report.facilityReportId === facilityReportId);
      this.publish({ day: valid ? { status: "ready", value: report } : { status: "retryable_error" } });
    } catch {
      if (this.isCurrent(request)) this.publish({ day: { status: "retryable_error" } });
    }
  }

  async openStudent(row: Extract<StudentRow, { status: "available" }>) {
    const { day } = this.state;
    if (day.status !== "ready") return;
    const { facilityId, serviceDate, students } = day.value;
    if (!students.some((student) => student.status === "available" && student.studentId === row.studentId
      && sameReport(student, row))) return;
    const target = { facilityId, serviceDate, studentId: row.studentId, reportId: row.reportId, revision: row.revision };
    const request = this.begin();
    this.publish({ detail: { status: "loading" } });
    if (!this.isCurrent(request)) return;
    const detail = await this.readStudentDetail(target, request);
    if (!detail || !this.isCurrent(request)) return;
    this.publish({ detail: { status: "ready", value: detail } });
    await this.resolveConfirmation(detail, request, "read");
  }

  private async readStudentDetail(target: StudentTarget, request: AbortController): Promise<Detail | undefined> {
    try {
      const response = await this.source.readStudent(target, request.signal);
      if (!this.isCurrent(request)) return;
      if (response.status !== "available") {
        if (response.status === "forbidden") this.deny();
        else this.publish({ detail: { status: response.status } });
        return;
      }
      const { report } = response;
      const [manifest] = report.students;
      const [document] = report.reports;
      if (report.scope !== "student" || !sameDay(report, target) || report.students.length !== 1
        || manifest?.status !== "available" || manifest.studentId !== target.studentId || !sameReport(manifest, target)
        || report.reports.length !== 1 || !document || !sameReport(document, target)
        || document.facts.studentId !== target.studentId || !sameDay(document.facts.period, target)) {
        this.publish({ detail: { status: "retryable_error" } });
        return;
      }
      return {
        target,
        document,
        evidence: selectedEvidence(report, target, document),
        confirmation: { status: "loading" },
        confirmationAccess: "unchecked",
      };
    } catch {
      if (this.isCurrent(request)) this.publish({ detail: { status: "retryable_error" } });
    }
  }

  async retryConfirmation() {
    const { detail } = this.state;
    if (detail.status !== "ready" || detail.value.confirmation.status !== "read_failed" || !this.request) return;
    await this.resolveConfirmation(detail.value, this.request, "read");
  }

  async confirm() {
    const { detail } = this.state;
    if (detail.status !== "ready" || detail.value.confirmationAccess !== "allowed" || !this.request) return;
    const { status } = detail.value.confirmation;
    if (status !== "unconfirmed" && status !== "save_failed") return;
    await this.resolveConfirmation(detail.value, this.request, "save");
  }

  private async assigned(target: StudentTarget, request: AbortController, fresh = false) {
    const { day } = this.state;
    if (day.status !== "ready") return false;
    try {
      return await this.assignment.check(target, { scope: day.value.scope, fresh }, request.signal);
    } catch {
      return false;
    }
  }

  private async recheckDeniedSave(target: StudentTarget, request: AbortController) {
    const checked = await this.readStudentDetail(target, request);
    if (!checked || !this.isCurrent(request)) return;
    // Keep the revision readable after the exact read succeeds. Only a new selection may offer a write again.
    const stillAssigned = await this.assigned(target, request, true);
    if (!this.isCurrent(request)) return;
    const detail: Detail = { ...checked, confirmationAccess: stillAssigned ? "denied" : "read_only" };
    this.publish({ detail: { status: "ready", value: detail } });
    await this.resolveConfirmation(detail, request, "read");
  }

  private async resolveConfirmation(detail: Detail, request: AbortController, operation: "read" | "save") {
    if (!this.isCurrent(request)) return;
    const target = confirmationTarget(detail.target);
    const failure = operation === "read" ? "read_failed" : "save_failed";
    const update = (confirmation: Confirmation, access?: ConfirmationAccess) => {
      const latest = this.state.detail;
      if (this.isCurrent(request) && latest.status === "ready") {
        this.publish({ detail: { status: "ready", value: {
          ...latest.value, confirmation, confirmationAccess: access ?? latest.value.confirmationAccess,
        } } });
      }
    };
    update({ status: operation === "read" ? "loading" : "saving" });
    if (!this.isCurrent(request)) return;
    try {
      const response = await (operation === "read"
        ? this.source.readConfirmation(target, request.signal)
        : this.source.confirm(target, request.signal));
      if (!this.isCurrent(request)) return;
      if (response.status === "forbidden") {
        if (operation === "read") this.deny();
        else {
          this.assignment.cancel();
          update({ status: "loading" }, "denied");
          if (this.isCurrent(request)) await this.recheckDeniedSave(detail.target, request);
        }
        return;
      }
      if (response.status === "target_not_found") {
        this.publish({ detail: { status: "not_found" } });
        return;
      }
      if (response.status === "confirmed") {
        const actual = response.confirmation.target;
        if (actual.facilityId === target.facilityId && actual.studentId === target.studentId && sameReport(actual, target)) {
          update(response);
          return;
        }
      }
      if (operation === "read" && response.status === "unconfirmed") {
        let access = detail.confirmationAccess;
        if (access === "unchecked") access = await this.assigned(detail.target, request) ? "allowed" : "read_only";
        update(response, access);
        return;
      }
      update({ status: failure });
    } catch {
      if (this.isCurrent(request)) update({ status: failure });
    }
  }
}
