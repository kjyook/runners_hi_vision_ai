import type { ReportDaySegment } from "@runners-high/contracts";

// Only explicit inactive spans separate rows. Keep unknown portions between observations.
export function observationTracks(segments: readonly ReportDaySegment[]): ReportDaySegment[][] {
  const tracks: ReportDaySegment[][] = [];
  let current: ReportDaySegment[] = [];
  let lastSignal = 0;
  const finish = () => {
    if (lastSignal) tracks.push(current.slice(0, lastSignal));
    current = [];
    lastSignal = 0;
  };
  for (const segment of segments) {
    if (segment.status === "inactive") {
      finish();
      continue;
    }
    const signal = segment.photo || segment.status !== "unknown" || !!segment.observations?.length;
    if (current.length || signal) current.push(segment);
    if (signal) lastSignal = current.length;
  }
  finish();
  return tracks;
}
