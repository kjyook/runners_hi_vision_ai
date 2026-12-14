import { createRosterSnapshot, validateFocusSummary, type ManagementReason } from "@runners-high/contracts";
import { analyzeEpisodes } from "./episodes.js";
import { aggregateStudentMetrics } from "./metrics.js";
import { prepareStudent } from "./preparation.js";
import { validateAggregationInput } from "./validation.js";
import type { FacilityAggregate } from "./types.js";

/** A pure, scoped read calculation. Authentication, persistence and publication are separate adapters. */
export function aggregateFacility(value: unknown): FacilityAggregate {
  const checked = validateAggregationInput(value);
  if (!checked.ok) return { status: "invalid_input", issues: checked.issues };
  const input = checked.value;
  const roster = createRosterSnapshot(input.rosterPages, input.period);
  if (!roster.ok) return { status: "invalid_input", issues: roster.issues.map((i) => `${i.path}:${i.code}`) };
  if (roster.value.status === "unavailable") return { status: "roster_unavailable", roster: roster.value };
  if (roster.value.effectiveAt > input.dataCutoff) return { status: "invalid_input", issues: ["roster_after_cutoff"] };
  const students = roster.value.students.map(({ studentId }) => {
    try {
      const prepared = prepareStudent(input, studentId);
      const aggregate = aggregateStudentMetrics(prepared, analyzeEpisodes(prepared));
      if (!validateFocusSummary(aggregate.focus).ok) throw new Error("invalid_focus_output");
      return { status: "available" as const, studentId, aggregate };
    } catch {
      // Preserve the full roster without publishing a fake empty/successful student report.
      return { status: "failed" as const, studentId, reason: "processing_failed" as const };
    }
  });
  const reasons: ManagementReason[] = ["absence_observed", "phone_interaction_observed", "desk_resting_observed"];
  const byReason = { absence_observed: 0, phone_interaction_observed: 0, desk_resting_observed: 0 };
  let managementStudents = 0; let limitedStudents = 0; let processingFailedStudents = 0;
  for (const student of students) {
    if (student.status === "failed") { processingFailedStudents++; continue; }
    const seen = new Set(student.aggregate.findings.map((f) => f.reason));
    if (reasons.some((reason) => seen.has(reason))) managementStudents++;
    for (const reason of reasons) if (seen.has(reason)) byReason[reason]++;
    if (student.aggregate.facts.quality !== "sufficient") limitedStudents++;
  }
  return { status: "available", roster: roster.value, students,
    counts: { rosterStudents: students.length, managementStudents, limitedStudents, processingFailedStudents, byReason } };
}
