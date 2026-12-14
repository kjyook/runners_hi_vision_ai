import type { TeacherIntervalEvidenceTarget } from "@runners-high/contracts";
import type { IntervalEvidenceSource } from "../interval-evidence-read/source.ts";

export type TeacherObservationEvidencePort = IntervalEvidenceSource<TeacherIntervalEvidenceTarget>;

/** Photos and the open observation detail must share the same current directory proof. */
export function bindObservationEvidenceSource(
  source: TeacherObservationEvidencePort,
  expectedDirectoryVersion: string,
): TeacherObservationEvidencePort {
  return {
    async list(target, signal) {
      const result = await source.list(target, signal);
      if (result.status === "available" && result.directoryVersion !== expectedDirectoryVersion) {
        return { status: "scope_changed" };
      }
      return result;
    },
    read(target, ref, directoryVersion, signal) {
      if (directoryVersion !== expectedDirectoryVersion) return Promise.resolve({ status: "scope_changed" });
      return source.read(target, ref, directoryVersion, signal);
    },
    cancelPending() { source.cancelPending(); },
  };
}
