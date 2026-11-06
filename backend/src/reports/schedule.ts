import { isServiceInstant, validateStudyPeriod, type StudyPeriod } from "@runners-high/contracts";

export type ReportPublicationSlot = "first_22" | "supplement_02";
/** Required per-operating-day inputs. No default operating-day boundary or receipt cutoff. */
export interface ReportSchedule {
  readonly period: StudyPeriod;
  readonly firstDataCutoff: string;
  readonly supplementDataCutoff: string;
}
export type ReportTriggerPlan =
  | { readonly status: "invalid_configuration"; readonly reason: "invalid_period" | "invalid_cutoff" | "invalid_trigger" }
  | { readonly status: "not_due"; readonly scheduledAt: string }
  | { readonly status: "due"; readonly slot: ReportPublicationSlot; readonly scheduledAt: string;
      readonly dataCutoff: string; readonly period: StudyPeriod; readonly triggeredAt: string };

/**
 * Internal scheduled-job planning only. A retry always uses the same slot cutoff, never "now".
 * Publication handles atomicity, unchanged-input suppression and delayed-first recovery separately.
 * No automatic correction slot after 02:00 is provided.
 */
export function planReportTrigger(schedule: ReportSchedule, slot: ReportPublicationSlot, now: string): ReportTriggerPlan {
  const checked = validateStudyPeriod(schedule.period);
  if (!checked.ok) return { status: "invalid_configuration", reason: "invalid_period" };
  if (!isServiceInstant(now) || !["first_22", "supplement_02"].includes(slot))
    return { status: "invalid_configuration", reason: "invalid_trigger" };
  const period = checked.value;
  const firstAt = new Date(`${period.serviceDate}T22:00:00.000+09:00`).toISOString();
  const supplementAt = new Date(Date.parse(firstAt) + 4 * 60 * 60 * 1000).toISOString();
  if (!isServiceInstant(schedule.firstDataCutoff) || !isServiceInstant(schedule.supplementDataCutoff)
    || schedule.firstDataCutoff < period.end || schedule.firstDataCutoff > firstAt
    || schedule.supplementDataCutoff < schedule.firstDataCutoff || schedule.supplementDataCutoff > supplementAt)
    return { status: "invalid_configuration", reason: "invalid_cutoff" };
  const scheduledAt = slot === "first_22" ? firstAt : supplementAt;
  if (now < scheduledAt) return { status: "not_due", scheduledAt };
  return { status: "due", slot, scheduledAt, period,
    dataCutoff: slot === "first_22" ? schedule.firstDataCutoff : schedule.supplementDataCutoff,
    triggeredAt: now };
}
