import { isServiceRecord, parseLoginCsrf } from "@runners-high/contracts";
import type {
  ConfirmationResponse, ConfirmationTarget, DayReport, DayTarget, EvidenceResponse, ReportResponse, StudentTarget,
  TeacherReportSource,
} from "./contract.ts";

const path = (...parts: (string | number)[]) => "/api/reports/" + parts.map((part) => encodeURIComponent(part)).join("/");
const studentPath = (target: StudentTarget) => path(target.facilityId, target.serviceDate, "students", target.studentId,
  target.reportId, "revisions", target.revision);
const confirmationPath = (target: ConfirmationTarget) => path(target.facilityId, "students", target.studentId,
  target.reportId, "revisions", target.revision, "confirmation");

function forbidden(status: number) { return status === 401 || status === 403; }

async function json(response: Response): Promise<unknown> {
  if (!/^application\/json(?:\s*;|$)/i.test(response.headers.get("Content-Type") ?? "")) return null;
  try { return await response.json(); } catch { return null; }
}

export function createTeacherReportSource(fetcher: typeof fetch = globalThis.fetch.bind(globalThis)): TeacherReportSource {
  const request = (url: string, signal: AbortSignal, init: RequestInit = {}) => fetcher(url, {
    ...init, credentials: "same-origin", mode: "same-origin", cache: "no-store", redirect: "error", signal,
  });
  const deadline = (signal: AbortSignal) => AbortSignal.any([signal, AbortSignal.timeout(15_000)]);

  async function report(url: string, signal: AbortSignal, allowMissingRoster = false): Promise<ReportResponse> {
    const response = await request(url, deadline(signal));
    if (forbidden(response.status)) return { status: "forbidden" };
    if (response.status === 400) return { status: "invalid_request" };
    if (response.status === 404) return { status: "not_found" };
    if (response.status === 200) {
      const body = await json(response);
      if (allowMissingRoster && isServiceRecord(body) && body.status === "roster_unavailable") {
        return { status: "roster_unavailable" };
      }
      if (isServiceRecord(body) && body.status === "available" && isServiceRecord(body.report)
        && Array.isArray(body.report.students) && Array.isArray(body.report.reports)
        && isServiceRecord(body.report.counts)) {
        return { status: "available", report: body.report as unknown as DayReport };
      }
    }
    return { status: "retryable_error" };
  }

  async function confirmation(target: ConfirmationTarget, signal: AbortSignal, write: boolean): Promise<ConfirmationResponse> {
    const operation = deadline(signal);
    let init: RequestInit = {};
    if (write) {
      const response = await request("/api/auth/csrf", operation);
      if (forbidden(response.status)) return { status: "forbidden" };
      const csrf = response.status === 200 && parseLoginCsrf(await json(response));
      if (!csrf) return { status: "retryable_error" };
      init = { method: "POST", headers: { [csrf.headerName]: csrf.token } };
    }
    const response = await request(confirmationPath(target), operation, init);
    if (forbidden(response.status)) return { status: "forbidden" };
    if (response.status === 400) return { status: "invalid_request" };
    if (response.status === 404) return { status: "target_not_found" };
    if (response.status === 200) {
      const body = await json(response);
      if (isServiceRecord(body)) {
        if (body.status === "unconfirmed" && !write) return { status: "unconfirmed" };
        if (body.status === "confirmed" && isServiceRecord(body.confirmation) && isServiceRecord(body.confirmation.target)
          && typeof body.confirmation.confirmedAt === "string" && Number.isFinite(Date.parse(body.confirmation.confirmedAt))) {
          return body as unknown as ConfirmationResponse;
        }
      }
    }
    return { status: "retryable_error" };
  }

  return {
    readDay(target: DayTarget & { revision?: number }, signal) {
      const query = target.revision === undefined ? "" : "?facilityRevision=" + target.revision;
      return report(path(target.facilityId, target.serviceDate) + query, signal, target.revision === undefined);
    },
    readStudent(target, signal) {
      return report(studentPath(target), signal);
    },
    readConfirmation(target, signal) {
      return confirmation(target, signal, false);
    },
    confirm(target, signal) {
      return confirmation(target, signal, true);
    },
    async readEvidence(target, evidence, signal): Promise<EvidenceResponse> {
      const url = studentPath(target) + "/evidence/" + encodeURIComponent(evidence.evidenceId)
        + "/" + encodeURIComponent(evidence.contentHash);
      const response = await request(url, deadline(signal));
      if (forbidden(response.status)) return { status: "forbidden" };
      if (response.status === 410) return { status: "expired" };
      if (response.status === 404) return { status: "unavailable" };
      if (response.status === 200 && ["image/jpeg", "image/png", "image/webp"].includes(response.headers.get("Content-Type") ?? "")) {
        const blob = await response.blob();
        if (blob.size > 0) return { status: "available", blob };
      }
      return { status: "retryable_error" };
    },
  };
}
