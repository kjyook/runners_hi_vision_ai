import { createHash } from "node:crypto";
import type { AttentionEpisode, EvidencePointer, ManagementReason } from "@runners-high/contracts";
import type {
  AbsenceDisposition, AggregateFinding, EpisodeAnalysis, PreparedObservation, PreparedStudent,
} from "./types.js";

const reasons: readonly ManagementReason[] = ["absence_observed", "phone_interaction_observed", "desk_resting_observed"];

function id(prefix: string, values: readonly unknown[]): string {
  return `${prefix}-${createHash("sha256").update(JSON.stringify(values)).digest("hex")}`;
}

function periodKey(input: PreparedStudent, at: string): string {
  const ordinal = Math.floor((Date.parse(at) - Date.parse(input.period.start)) / (input.policy.periodMinutes * 60_000));
  return `${input.period.serviceDate}:period:${ordinal}`;
}

function eligible(row: PreparedObservation): boolean {
  return row.kind === "observation" && row.capture !== null && row.hasReceivedObservation
    && row.targetEligible && row.status === "eligible" && row.factors !== null;
}

/** Structural adjacency is supplied by preparation, not inferred from elapsed wall time. */
function adjacent(previous: PreparedObservation, current: PreparedObservation): boolean {
  return current.contiguousToPrevious && current.continuityKey !== null
    && current.continuityKey === previous.continuityKey && current.at > previous.at
    && previous.capture?.submission.sessionId !== null
    && previous.capture?.submission.sessionId === current.capture?.submission.sessionId;
}

function evidence(rows: readonly PreparedObservation[]): EvidencePointer[] {
  const refs = new Map<string, EvidencePointer>();
  for (const row of rows) {
    const ref = row.capture?.submission.imageRef;
    if (ref) refs.set(JSON.stringify([ref.evidenceId, ref.contentHash]), { ...ref });
  }
  return [...refs.values()].sort((a, b) => a.evidenceId.localeCompare(b.evidenceId) || a.contentHash.localeCompare(b.contentHash));
}

function positive(row: PreparedObservation, reason: ManagementReason): boolean {
  if (!eligible(row)) return false;
  if (reason === "absence_observed") return row.factors!.person_visible === "no";
  if (row.factors!.person_visible !== "yes") return false;
  if (reason === "phone_interaction_observed") return !row.authorizedPhoneStudy && row.factors!.phone_interaction === "yes";
  return row.factors!.desk_resting === "yes";
}

interface RawEpisode {
  readonly reason: ManagementReason;
  readonly rows: PreparedObservation[];
}

function rawEpisodes(rows: readonly PreparedObservation[]): RawEpisode[] {
  const result: RawEpisode[] = [];
  const current = new Map<ManagementReason, RawEpisode>();
  let previous: PreparedObservation | undefined;
  for (const row of rows) {
    for (const reason of reasons) {
      if (!positive(row, reason) || row.capture?.submission.sessionId == null) {
        current.delete(reason);
        continue;
      }
      let episode = current.get(reason);
      if (!episode || !previous || !adjacent(previous, row) || previous.operatingDayKey !== row.operatingDayKey) {
        episode = { reason, rows: [] };
        current.set(reason, episode);
        result.push(episode);
      }
      episode.rows.push(row);
    }
    previous = row;
  }
  return result;
}

/** Return confirmation and grace history deliberately do not use management episode boundaries. */
function absenceHistory(input: PreparedStudent, rows: readonly PreparedObservation[]): AbsenceDisposition[] {
  const result: AbsenceDisposition[] = [];
  const policy = input.policy.focus;
  let state: "unknown" | "ready" | "absent" = "unknown";
  let origin: PreparedObservation | null = null;
  let returnFirst: string | null = null;
  let returnCount = 0;
  let previous: PreparedObservation | undefined;
  for (let index = 0; index < rows.length; index += 1) {
    const row = rows[index]!;
    if (index === 0 && row.historyOriginKnown) state = "ready";
    if (previous && !adjacent(previous, row)) {
      state = "unknown";
      origin = null;
      returnFirst = null;
      returnCount = 0;
    }
    const person = eligible(row) ? row.factors!.person_visible : "unknown";
    if (person === "unknown") {
      state = "unknown";
      origin = null;
      returnFirst = null;
      returnCount = 0;
    } else if (person === "yes") {
      if (returnFirst === null) returnFirst = row.at;
      returnCount += 1;
      if (policy && returnCount >= policy.minReturnObservations
        && Date.parse(row.at) - Date.parse(returnFirst) >= policy.minReturnSpanMs) {
        state = "ready";
        origin = null;
      }
      // An isolated presence prediction does not establish a return or issue another grace period.
    } else {
      returnFirst = null;
      returnCount = 0;
      if (state === "ready") {
        state = "absent";
        origin = row;
      }
      if (row.inWindow && row.withinDay) {
        const known = policy !== null && state === "absent" && origin !== null;
        result.push({ captureId: row.capture!.submission.captureId,
          disposition: !known ? "unknown" : Date.parse(row.at) - Date.parse(origin!.at) > policy.graceMs ? "charged" : "grace",
          originObservedAt: known ? origin!.at : null,
          chainId: known ? id("absence", [input.period.facilityId, input.studentId,
            origin!.capture!.submission.sessionId, origin!.capture!.submission.captureId]) : null });
      }
    }
    previous = row;
  }
  return result;
}

/** No threshold or model-quality default is selected here. All policies are explicit inputs. */
export function analyzeEpisodes(input: PreparedStudent): EpisodeAnalysis {
  // Future rows must not resolve/extend an episode in an earlier window, even for an internal caller.
  // Known nonanalysis captures remain in the raw/excluded counts, but are not events in the
  // analysis sequence. Actual analysis unknown/failure/missing rows must still break continuity.
  const rows = input.rows.filter((row) => row.at < input.window.end && row.at <= input.dataCutoff
    && !(row.kind === "observation" && row.exclusionReasons.includes("not_analysis_target")))
    .slice().sort((a, b) => a.at.localeCompare(b.at) || a.key.localeCompare(b.key));
  const absence = absenceHistory(input, rows);
  const policy = input.policy.attention;
  const qualityAllowed = input.policy.qualityEvidenceRef !== null
    && (input.policy.modelQuality === "field_validated"
      || input.policy.mode === "research" && input.policy.modelQuality === "research_validated");
  const limitations: string[] = [];
  if (!policy) limitations.push("attention_policy_unconfigured");
  else if (!qualityAllowed) limitations.push("attention_quality_unverified");
  if (absence.some((item) => item.disposition === "unknown"))
    limitations.push(input.policy.focus === null ? "absence_policy_unconfigured" : "absence_continuity_unknown");

  const episodeRows = new Map<string, readonly PreparedObservation[]>();
  const originPeriods = new Map<string, string>();
  const episodes: AttentionEpisode[] = [];
  for (const raw of rawEpisodes(rows)) {
    const selected = raw.rows.filter((row) => row.inWindow && row.withinDay);
    if (selected.length === 0) continue;
    const first = selected[0]!;
    const last = selected[selected.length - 1]!;
    const origin = raw.rows[0]!;
    const episodeId = id("episode", [input.period.facilityId, input.studentId,
      origin.capture!.submission.sessionId, origin.operatingDayKey, raw.reason, origin.capture!.submission.captureId]);
    const rule = policy?.rules[raw.reason];
    const span = Date.parse(last.at) - Date.parse(first.at);
    let maxGap = 0;
    for (let index = 1; index < selected.length; index += 1)
      maxGap = Math.max(maxGap, Date.parse(selected[index]!.at) - Date.parse(selected[index - 1]!.at));
    episodes.push({ episodeId, facilityId: input.period.facilityId, studentId: input.studentId,
      sessionId: first.capture!.submission.sessionId!, reason: raw.reason,
      firstObservedAt: first.at, lastObservedAt: last.at,
      captureIds: selected.map((row) => row.capture!.submission.captureId), maxObservedGapMs: maxGap,
      policyVersion: policy?.version ?? null,
      status: rule && qualityAllowed && selected.length >= rule.minObservations && span >= rule.minSpanMs ? "candidate" : "limited",
      evidenceRefs: evidence(selected) });
    episodeRows.set(episodeId, selected);
    // One maximal episode contributes to one repetition period, even when its observations span many bins.
    originPeriods.set(episodeId, periodKey(input, origin.at));
  }
  episodes.sort((a, b) => a.firstObservedAt.localeCompare(b.firstObservedAt)
    || a.reason.localeCompare(b.reason) || a.episodeId.localeCompare(b.episodeId));
  const findings: AggregateFinding[] = [];
  if (policy && qualityAllowed) {
    for (const reason of reasons) {
      const candidates = episodes.filter((episode) => episode.reason === reason && episode.status === "candidate");
      const rule = policy.rules[reason];
      const periods = [...new Set(candidates.map((episode) => originPeriods.get(episode.episodeId)!))].sort();
      if (candidates.length >= rule.minEpisodesForRepeat && periods.length >= rule.minPeriodsForRepeat) {
        const episodeIds = candidates.map((episode) => episode.episodeId);
        findings.push({ findingId: id("finding", [policy.version, "repeated_across_periods", reason, episodeIds]),
          reason, kind: "repeated_across_periods", episodeIds, periodKeys: periods,
          evidenceRefs: evidence(candidates.flatMap((episode) => [...episodeRows.get(episode.episodeId)!])) });
      } else {
        for (const episode of candidates) {
          if (Date.parse(episode.lastObservedAt) - Date.parse(episode.firstObservedAt) < rule.prolongedSpanMs) continue;
          findings.push({ findingId: id("finding", [policy.version, "single_prolonged", reason, episode.episodeId]),
            reason, kind: "single_prolonged", episodeIds: [episode.episodeId],
            periodKeys: [...new Set(episodeRows.get(episode.episodeId)!.map((row) => periodKey(input, row.at)))].sort(),
            evidenceRefs: episode.evidenceRefs });
        }
      }
    }
  }
  return { absence, episodes, findings, limitations };
}
