import type { FacilityReportRevision, ManagementReason, StudentReportDocument } from "@runners-high/contracts";

type FacilityRevision = Pick<FacilityReportRevision, "facilityReportId" | "revision">;
export type StudentRow = FacilityReportRevision["students"][number];
export type DayTarget = { facilityId: string; serviceDate: string };
export type StudentTarget = DayTarget & { studentId: string; reportId: string; revision: number };
export type ConfirmationTarget = Omit<StudentTarget, "serviceDate">;

export type TeacherStudentReport = StudentReportDocument;
export type EvidenceAvailability = StudentReportDocument["evidenceRefs"][number] & {
  reportId: string;
  reportRevision: number;
  status: "pending" | "unavailable" | "available";
};

export type DayReport = DayTarget & FacilityRevision & Pick<FacilityReportRevision,
  "publishedAt" | "dataCutoff" | "publicationSlot" | "publicationState" | "students"> & {
  scope: "facility" | "assigned_students" | "student";
  publicationKind: "first" | "delayed_first" | "supplement";
  supersedes: FacilityRevision | null;
  counts: {
    rosterStudents: number;
    managementStudents: number;
    limitedStudents: number;
    processingFailedStudents: number;
    byReason: Readonly<Record<ManagementReason, number>>;
  };
  reports: readonly TeacherStudentReport[];
  studentLabels?: Readonly<Record<string, string>>;
  evidenceAvailability?: readonly EvidenceAvailability[];
};

export type ReadFailure = "forbidden" | "not_found" | "roster_unavailable" | "retryable_error" | "invalid_request";
export type ReportResponse =
  | { status: "available"; report: DayReport }
  | { status: ReadFailure; reason?: string };

export type ConfirmationReceipt = {
  schemaVersion: 1;
  confirmationId: string;
  target: ConfirmationTarget;
  confirmedByAccountId: string;
  confirmedAt: string;
};

export type ConfirmationResponse =
  | { status: "confirmed"; confirmation: ConfirmationReceipt }
  | { status: "unconfirmed" | "target_not_found" | "forbidden" | "retryable_error" | "invalid_request"; reason?: string };

export type EvidenceResponse = { status: "available"; blob: Blob }
  | { status: "forbidden" | "expired" | "unavailable" | "retryable_error" };

export interface TeacherReportSource {
  readDay(target: DayTarget & { revision?: number }, signal: AbortSignal): Promise<ReportResponse>;
  readStudent(target: StudentTarget, signal: AbortSignal): Promise<ReportResponse>;
  readConfirmation(target: ConfirmationTarget, signal: AbortSignal): Promise<ConfirmationResponse>;
  confirm(target: ConfirmationTarget, signal: AbortSignal): Promise<ConfirmationResponse>;
  readEvidence?(target: StudentTarget, evidence: EvidenceAvailability, signal: AbortSignal): Promise<EvidenceResponse>;
}
