import {
  authorizeServiceAccess, hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type FacilityReportRevision, type ManagementReason, type StudentReportDocument,
} from "@runners-high/contracts";
import type { PublicationReadRepository, PublishedReportBundle } from "./publication.js";

export interface ReportReadRequest {
  readonly facilityId: string;
  readonly serviceDate: string;
  readonly studentId: string | null;
  readonly revision: number | null;
}
export interface ScopedReportView {
  readonly facilityId: string;
  readonly serviceDate: string;
  readonly facilityReportId: string;
  readonly revision: number;
  readonly publicationSlot: FacilityReportRevision["publicationSlot"];
  readonly publicationKind: PublishedReportBundle["metadata"]["publicationKind"];
  readonly publishedAt: string;
  readonly dataCutoff: string;
  readonly scope: "facility" | "assigned_students" | "student";
  /** Recomputed only for visible students, never copied from the whole-facility totals. */
  readonly counts: PublishedReportBundle["counts"];
  readonly students: FacilityReportRevision["students"];
  readonly reports: readonly StudentReportDocument[];
  readonly evidenceSelections: PublishedReportBundle["evidenceSelections"];
}
export type ReportReadResult =
  | { readonly status: "available"; readonly report: ScopedReportView }
  | { readonly status: "invalid_request" | "not_found" }
  | { readonly status: "forbidden"; readonly reason: string }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" | "invalid_stored_report" };

function validRequest(value: unknown): value is ReportReadRequest {
  return isServiceRecord(value) && hasServiceKeys(value, ["facilityId", "serviceDate", "studentId", "revision"])
    && isServiceId(value.facilityId) && (value.studentId === null || isServiceId(value.studentId))
    && typeof value.serviceDate === "string" && /^\d{4}-\d{2}-\d{2}$/.test(value.serviceDate)
    && isServiceInstant(`${value.serviceDate}T00:00:00.000Z`)
    && (value.revision === null || typeof value.revision === "number" && Number.isSafeInteger(value.revision) && value.revision > 0);
}

function validStoredScope(bundle: PublishedReportBundle, request: ReportReadRequest): boolean {
  const { facility, reports } = bundle;
  const period = facility.roster.period;
  if (period.facilityId !== request.facilityId || period.serviceDate !== request.serviceDate
    || request.revision !== null && facility.revision !== request.revision
    || facility.roster.status !== "ready" || facility.publicationState === "roster_unavailable") return false;
  const members = new Set(facility.roster.students.map((row) => row.studentId));
  const manifest = new Set(facility.students.map((row) => row.studentId));
  if (members.size !== facility.roster.students.length || manifest.size !== facility.students.length
    || members.size !== manifest.size || [...members].some((id) => !manifest.has(id))) return false;
  const ids = new Set(reports.map((report) => report.facts.studentId));
  if (ids.size !== reports.length || reports.length !== facility.students.filter((row) => row.status === "available").length) return false;
  for (const row of facility.students) {
    const report = reports.find((item) => item.facts.studentId === row.studentId);
    if (row.status === "failed") { if (report !== undefined) return false; continue; }
    if (!report || report.reportId !== row.reportId || report.revision !== row.revision
      || report.facts.period.facilityId !== period.facilityId || report.facts.period.serviceDate !== period.serviceDate
      || report.facts.period.start !== period.start || report.facts.period.end !== period.end
      || report.facts.input.dataCutoff !== facility.dataCutoff || report.publishedAt !== facility.publishedAt) return false;
  }
  return bundle.evidenceSelections.every((selection) => facility.students.some((row) => row.status === "available"
    && row.studentId === selection.studentId && row.reportId === selection.reportId && row.revision === selection.revision));
}

/**
 * The caller must load a new provider-verified server context for this request time.
 * A JSON role/session from request.body cannot create the opaque context accepted by access policy.
 * This is a read service; HTTP authentication and persistent storage adapters remain separate.
 */
export async function readPublishedReport(
  repository: PublicationReadRepository, clock: { now(): string }, context: unknown, request: unknown,
): Promise<ReportReadResult> {
  if (!validRequest(request)) return { status: "invalid_request" };
  try {
    const access = authorizeServiceAccess(context, { action: "report.read", facilityId: request.facilityId,
      studentId: request.studentId }, clock.now());
    if (!access.allowed) return { status: "forbidden", reason: access.reason };
    const bundle = request.revision === null ? await repository.getLatest(request.facilityId, request.serviceDate)
      : await repository.getRevision(request.facilityId, request.serviceDate, request.revision);
    if (bundle === null) return { status: "not_found" };
    if (!validStoredScope(bundle, request)) return { status: "retryable_error", reason: "invalid_stored_report" };
    const allowed = access.scope.kind === "students" ? new Set(access.scope.studentIds) : null;
    const visible = (id: string) => (allowed === null || allowed.has(id)) && (request.studentId === null || request.studentId === id);
    const students = bundle.facility.students.filter((row) => visible(row.studentId));
    if (request.studentId !== null && students.length === 0) return { status: "not_found" };
    const reports = bundle.reports.filter((report) => visible(report.facts.studentId));
    const counts: PublishedReportBundle["counts"] = {
      rosterStudents: students.length, managementStudents: 0,
      limitedStudents: reports.filter((report) => report.facts.quality !== "sufficient").length,
      processingFailedStudents: students.filter((student) => student.status === "failed").length,
      byReason: { absence_observed: 0, phone_interaction_observed: 0, desk_resting_observed: 0 },
    };
    let managementStudents = 0;
    const byReason: Record<ManagementReason, number> = { ...counts.byReason };
    for (const report of reports) {
      const reasons = new Set<ManagementReason>();
      for (const finding of report.findings) {
        if (finding.kind !== "repeated_across_periods" && finding.kind !== "single_prolonged") continue;
        for (const id of finding.episodeIds) {
          const episode = report.facts.episodes.find((item) => item.episodeId === id);
          if (!episode || episode.facilityId !== request.facilityId || episode.studentId !== report.facts.studentId)
            return { status: "retryable_error", reason: "invalid_stored_report" };
          reasons.add(episode.reason);
        }
      }
      if (reasons.size > 0) managementStudents++;
      for (const reason of reasons) byReason[reason]++;
    }
    const { facility } = bundle;
    // Build an allow-list response. Do not leak whole roster, global counts, policy manifests or hidden evidence.
    return { status: "available", report: structuredClone({ facilityId: request.facilityId, serviceDate: request.serviceDate,
      facilityReportId: facility.facilityReportId, revision: facility.revision, publicationSlot: facility.publicationSlot,
      publicationKind: bundle.metadata.publicationKind, publishedAt: facility.publishedAt, dataCutoff: facility.dataCutoff,
      scope: request.studentId !== null ? "student" : access.scope.kind === "facility" ? "facility" : "assigned_students",
      counts: { ...counts, managementStudents, byReason }, students, reports,
      evidenceSelections: bundle.evidenceSelections.filter((selection) => visible(selection.studentId)) }) };
  } catch { return { status: "retryable_error", reason: "dependency_failure" }; }
}
