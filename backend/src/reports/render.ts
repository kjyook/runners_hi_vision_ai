import type {
  AttentionEpisode, EvidencePointer, FocusWithheldReason, ManagementReason,
  ObservationRatio, RenderedStudentReport, ReportSentence,
} from "@runners-high/contracts";
import type { AggregateFinding, StudentAggregate } from "../aggregation/types.js";

export const reportTemplateVersion = "study-report-ko-v2";
const sortedUnique = <T extends string>(values: readonly T[]): T[] => [...new Set(values)].sort();
const managementLabels: Readonly<Record<ManagementReason, string>> = {
  absence_observed: "자리비움으로 분류된 관찰",
  phone_interaction_observed: "휴대전화 상호작용",
  desk_resting_observed: "엎드린 모습",
};
const actions: Readonly<Record<ManagementReason, string>> = {
  absence_observed: "근거 사진과 해당 촬영 구간의 이석 사유를 확인해 주세요.",
  phone_interaction_observed: "근거 사진을 보고 학습 목적의 휴대전화 사용인지 확인해 주세요.",
  desk_resting_observed: "근거 사진을 보고 휴식·졸음 여부를 확인해 주세요.",
};
const focusReasons: Readonly<Record<FocusWithheldReason, string>> = {
  no_observations: "분석 결과 없음",
  no_eligible_observations: "점수에 사용할 유효 관찰 부족",
  uncalibrated_model: "점수 보정 미확인",
  policy_unconfigured: "산정 기준 미설정",
  insufficient_coverage: "관찰 범위 또는 판독 자료 부족",
  mixed_sampling_policy: "서로 다른 촬영 주기·정책 혼합",
  incompatible_models: "함께 사용할 수 있는 모델 결과인지 미확인",
  session_unresolved: "학습 구간 미확인",
  quality_unverified: "분석 품질 미검증",
};
const limitations: Readonly<Record<string, string>> = {
  session_unresolved: "학습 구간 미확인", session_end_unknown: "학습 종료 미확인", learning_not_started: "학습 시작 기록 없음",
  automatic_pause_observation_gap: "자동 중단 구간의 관찰 부족", unknown_pause_observation_gap: "사유 미상 중단 구간의 관찰 부족",
  incomplete_session_history: "학습 이력 일부 미확인", overlapping_sessions: "중복된 학습 구간",
  schedule_unavailable: "예정 촬영 일정 미확인", unknown_capture_coverage: "예정 촬영 확인 범위 미확인",
  unknown_presence_coverage: "재석 판독 범위 미확인", insufficient_capture_coverage: "예정 촬영 중 수신 자료 부족",
  insufficient_presence_coverage: "재석 판독 범위 부족", insufficient_presence_observations: "재석 판독 자료 부족",
  insufficient_period_distribution: "특정 시간대에 치우친 관찰", no_observations: "분석 결과 없음", no_target_captures: "학습 집계 대상 사진 없음",
  mixed_sampling_policy: "서로 다른 촬영 정책 혼합", mixed_sampling_cadence: "서로 다른 촬영 주기 혼합",
  quality_unverified: "분석 품질 미검증", attention_quality_unverified: "관리 사유 판정 품질 미검증",
  attention_policy_unconfigured: "관리 사유 판정 기준 미설정", absence_policy_unconfigured: "이석 유예 기준 미설정",
  absence_continuity_unknown: "이석 관찰의 연결 여부 미확인", unplanned_capture: "예정 촬영과의 연결 미확인",
  ambiguous_schedule_mapping: "예정 촬영 연결이 모호한 자료", conflicting_capture: "같은 사진 ID의 기록 충돌",
  incompatible_observation_model: "집계에 사용할 수 있는 모델 결과인지 미확인",
};
const kindOrder: Readonly<Record<AggregateFinding["kind"], number>> = {
  repeated_across_periods: 0, single_prolonged: 1, limited_observation: 2, stable_study_observation: 3,
};
const koreanTime = new Intl.DateTimeFormat("en-CA", {
  timeZone: "Asia/Seoul", year: "numeric", month: "2-digit", day: "2-digit",
  hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23",
});
function time(at: string): string {
  const parts = Object.fromEntries(koreanTime.formatToParts(new Date(at)).map((part) => [part.type, part.value]));
  return `${parts.year}-${parts.month}-${parts.day} ${parts.hour}:${parts.minute}:${parts.second}`;
}
const number = (value: number) => value.toFixed(1).replace(/\.0$/, "");
const fraction = (ratio: ObservationRatio) => `${ratio.numerator}/${ratio.denominator}회${ratio.value === null ? "" : `(${number(ratio.value * 100)}%)`}`;
const isManagement = (finding: AggregateFinding): finding is AggregateFinding & { reason: ManagementReason } =>
  finding.reason === "absence_observed" || finding.reason === "phone_interaction_observed" || finding.reason === "desk_resting_observed";
const locator = (collection: string, key: string, value: string) => `${collection}[${key}=${JSON.stringify(value)}]`;
const sentence = (kind: ReportSentence["kind"], text: string, factPaths: readonly string[],
  findingIds: readonly string[] = [], episodeIds: readonly string[] = []): ReportSentence => ({
  kind, text, factPaths: sortedUnique(factPaths), findingIds: sortedUnique(findingIds), episodeIds: sortedUnique(episodeIds),
});

function findingText(finding: AggregateFinding, allowStable: boolean): string {
  if (isManagement(finding)) return finding.kind === "repeated_across_periods"
    ? `${managementLabels[finding.reason]}이 서로 다른 시간대에 반복됐습니다.`
    : `한 구간에서 ${managementLabels[finding.reason]}이 이어졌습니다. 반복 발생과는 구분해 확인해 주세요.`;
  if (finding.reason === "stable_study_observation" && allowStable) return "오늘 관찰된 학습 모습은 안정적입니다.";
  return "자료가 부족해 하루 종합 판단을 유보합니다.";
}

function evidence(aggregate: StudentAggregate): EvidencePointer[] {
  const refs = new Map<string, EvidencePointer>();
  for (const ref of [...aggregate.findings.flatMap((finding) => finding.evidenceRefs),
    ...aggregate.facts.episodes.flatMap((episode) => episode.evidenceRefs)]) {
    refs.set(JSON.stringify([ref.evidenceId, ref.contentHash]), { evidenceId: ref.evidenceId, contentHash: ref.contentHash });
  }
  return [...refs.values()].sort((a, b) => a.evidenceId.localeCompare(b.evidenceId) || a.contentHash.localeCompare(b.contentHash));
}

/** The caller must pass the exact periodMinutes used by aggregation; no rendering default is inferred. */
function periods(aggregate: StudentAggregate, periodMinutes: number) {
  const { period } = aggregate.facts;
  const duration = periodMinutes * 60_000;
  if (!Number.isSafeInteger(periodMinutes) || periodMinutes <= 0 || !Number.isSafeInteger(duration))
    throw new Error("invalid_report_period_context");
  const seen = new Set<string>();
  const prefix = `${period.serviceDate}:period:`;
  const first = Date.parse(period.start); const last = Date.parse(period.end);
  return aggregate.periodMetrics.map((entry) => {
    const ordinal = entry.periodKey.startsWith(prefix) ? entry.periodKey.slice(prefix.length) : "";
    if (!/^(0|[1-9]\d*)$/.test(ordinal) || !Number.isSafeInteger(Number(ordinal)) || seen.has(entry.periodKey))
      throw new Error("invalid_report_period_context");
    seen.add(entry.periodKey);
    const start = first + Number(ordinal) * duration; const end = Math.min(start + duration, last);
    if (!Number.isSafeInteger(start) || !Number.isFinite(first) || !Number.isFinite(last) || start < first || start >= last || end <= start)
      throw new Error("invalid_report_period_context");
    return { entry, start: new Date(start).toISOString(), end: new Date(end).toISOString() };
  }).sort((a, b) => a.start.localeCompare(b.start));
}

function episodeSentence(episode: AttentionEpisode, related: readonly AggregateFinding[]): ReportSentence {
  const path = locator("facts.episodes", "episodeId", episode.episodeId);
  return sentence("timeline", `${time(episode.firstObservedAt)}~${time(episode.lastObservedAt)}(한국 시간)의 `
    + `${episode.captureIds.length}개 촬영 시점에서 ${managementLabels[episode.reason]}이 확인됐습니다.`,
  [`${path}.firstObservedAt`, `${path}.lastObservedAt`, `${path}.captureIds`, `${path}.reason`],
  related.filter((finding) => finding.episodeIds.includes(episode.episodeId)).map((finding) => finding.findingId), [episode.episodeId]);
}

/** Consumes trusted aggregate facts; it does not classify images or create new management findings. */
export function renderStudentReport(aggregate: StudentAggregate, options: { readonly periodMinutes: number }): RenderedStudentReport {
  const ranges = periods(aggregate, options.periodMinutes);
  const { facts, counts, focus } = aggregate;
  const ordered = [...aggregate.findings].sort((a, b) => kindOrder[a.kind] - kindOrder[b.kind]
    || a.reason.localeCompare(b.reason) || a.findingId.localeCompare(b.findingId));
  const management = ordered.filter(isManagement);
  const stable = ordered.find((finding) => finding.reason === "stable_study_observation");
  const allowStable = stable !== undefined && facts.quality === "sufficient" && management.length === 0;
  const priority: RenderedStudentReport["priority"] = management[0]?.kind === "repeated_across_periods" ? "repeated_across_periods"
    : management.length > 0 ? "single_prolonged" : facts.quality !== "sufficient" ? "limited_observation"
      : allowStable ? "stable_study_observation" : "observation_only";
  let summary: string;
  if (management.length > 0) {
    summary = priority === "repeated_across_periods" ? "여러 시간대에 반복된 관찰이 있어 확인이 필요합니다."
      : "한 구간에서 이어진 관찰이 있어 확인이 필요합니다.";
    if (facts.quality !== "sufficient") summary += " 자료가 부족해 하루 종합 판단은 유보합니다.";
  } else if (facts.sessionState === "not_started") summary = "학습 시작 기록이 없어 학습 중 관찰을 확인할 수 없습니다.";
  else if (facts.sessionState === "unresolved") summary = "학습 구간을 확인할 수 없어 하루 종합 판단을 유보합니다.";
  else if (facts.sessionState === "end_unknown") summary = "학습 종료가 확인되지 않아 하루 종합 판단을 유보합니다.";
  else if (facts.quality === "no_data") summary = "학습 기록은 있으나 분석 결과가 없어 하루 종합 판단을 유보합니다.";
  else if (facts.quality !== "sufficient") summary = "자료가 부족해 하루 종합 판단을 유보합니다.";
  else if (allowStable) summary = "오늘 관찰된 학습 모습은 안정적입니다.";
  else summary = "관찰 결과를 요약했습니다. 하루 학습 태도를 단정할 근거는 부족합니다.";
  const summaryFindings = management.length > 0 ? management : allowStable ? [stable!] : ordered.filter((finding) => finding.reason === "limited_observation");
  const sentences: ReportSentence[] = [sentence("summary", summary, ["facts.quality", "facts.sessionState"],
    summaryFindings.map((finding) => finding.findingId), summaryFindings.flatMap((finding) => finding.episodeIds))];
  const findings = ordered.map((finding) => ({ findingId: finding.findingId, kind: finding.kind,
    episodeIds: sortedUnique(finding.episodeIds), text: findingText(finding, allowStable) }));
  const highlighted = findings.slice(0, 3);
  for (const finding of highlighted) sentences.push(sentence("finding", finding.text,
    [locator("content.supportingFacts.findings", "findingId", finding.findingId)], [finding.findingId], finding.episodeIds));

  const metricNames = { person_visible: "재석", reading_or_writing: "읽기·필기", phone_interaction: "휴대전화 상호작용",
    desk_resting: "엎드린 모습", head_down: "머리 숙임" } as const;
  for (const key of ["person_visible", "reading_or_writing", "phone_interaction", "desk_resting", "head_down"] as const) {
    const metric = facts.metrics[key];
    const prefix = key === "person_visible" ? "재석 여부를 판독할 수 있는 사진" : `재석 중 ${metricNames[key]} 판독이 가능한 사진`;
    sentences.push(sentence("metric", metric.denominator === 0 ? `${metricNames[key]} 비율은 판독 가능한 사진이 없어 산출하지 않았습니다.`
      : `${prefix} ${metric.denominator}회 중 ${metric.numerator}회(${number(metric.value! * 100)}%)에서 ${metricNames[key]} 관찰이 기록됐습니다.`,
    [`facts.metrics.${key}`]));
  }
  sentences.push(sentence("metric", aggregate.absenceRatio.denominator === 0 ? "자리비움 관찰 비율은 재석 여부의 판독 자료가 없어 산출하지 않았습니다."
    : `자리비움으로 분류된 관찰은 재석 여부를 판독한 사진 ${aggregate.absenceRatio.denominator}회 중 ${aggregate.absenceRatio.numerator}회(${number(aggregate.absenceRatio.value! * 100)}%)입니다.`,
  ["content.supportingFacts.absenceRatio"]));
  sentences.push(sentence("focus", focus.value === null
    ? `집중 추정 참고 지수는 산출하지 않았습니다. 사유: ${sortedUnique(focus.withheldReasons).map((reason) => focusReasons[reason]).join(", ")}.`
    : `집중 추정 참고 지수${focus.mode === "research" ? "(실험값)" : ""}는 ${number(focus.value)}점입니다. 사진에 나타난 학습 단서를 요약한 참고값입니다.`,
  ["facts.focus.value", "facts.focus.mode", "facts.focus.withheldReasons"]));
  sentences.push(sentence("focus", `자리비움으로 분류된 관찰 중 ${focus.graceAbsenceObservations}회는 점수 유예 대상이고, `
    + `${focus.countedAbsenceObservations}회는 유예 초과 대상입니다. `
    + `${aggregate.absence.filter((item) => item.disposition === "unknown").length}회는 유예 적용 여부를 확인할 수 없습니다. 유예된 관찰도 위 자리비움 기록에 남아 있습니다.`,
  ["facts.focus.graceAbsenceObservations", "facts.focus.countedAbsenceObservations", "content.supportingFacts.absenceRatio", "content.supportingFacts.undeterminedAbsenceObservations"]));

  for (const { entry, start, end } of ranges) {
    const path = locator("content.supportingFacts.periodMetrics", "periodKey", entry.periodKey);
    const presence = entry.metrics.person_visible; const reading = entry.metrics.reading_or_writing;
    sentences.push(sentence("timeline", `${time(start)}~${time(end)}(종료 시각 제외, 한국 시간)의 관찰: `
      + `재석 ${presence.denominator === 0 ? "판독 자료 없음" : fraction(presence)}, `
      + `재석 중 읽기·필기 ${reading.denominator === 0 ? "판독 자료 없음" : fraction(reading)}.`,
    ["facts.period", "content.supportingFacts.periodMinutes", `${path}.start`, `${path}.end`, `${path}.metrics.person_visible`, `${path}.metrics.reading_or_writing`]));
  }
  const episodes = [...facts.episodes].sort((a, b) => a.firstObservedAt.localeCompare(b.firstObservedAt)
    || a.reason.localeCompare(b.reason) || a.episodeId.localeCompare(b.episodeId));
  for (const episode of episodes) sentences.push(episodeSentence(episode, ordered));
  for (const reason of sortedUnique(management.map((finding) => finding.reason)) as ManagementReason[]) {
    const related = management.filter((finding) => finding.reason === reason);
    sentences.push(sentence("action", actions[reason], [], related.map((finding) => finding.findingId), related.flatMap((finding) => finding.episodeIds)));
  }
  if (facts.quality !== "sufficient") sentences.push(sentence("action", "촬영·분석 결과의 전달 상태와 확인 가능한 학습 구간을 살펴봐 주세요.",
    ["facts.quality", "facts.sessionState", "facts.limitations"]));
  else if (management.length === 0) sentences.push(sentence("action", "시간대별 관찰과 근거 사진을 함께 확인해 주세요.",
    ["facts.metrics", "facts.episodes"], allowStable ? [stable!.findingId] : []));
  const coverage = (ratio: ObservationRatio | null) => ratio === null ? "예정 수 미확인" : ratio.denominator === 0 ? "대상 예정 관찰 없음" : fraction(ratio);
  sentences.push(sentence("quality", `예정 촬영 확인 범위: ${coverage(aggregate.captureCoverage)}. 재석 판독 범위: ${coverage(aggregate.presenceCoverage)}.`,
    ["content.supportingFacts.captureCoverage", "content.supportingFacts.presenceCoverage"]));
  sentences.push(sentence("quality", `수신 사진 ${counts.capturesReceived}회, 분석 결과 ${counts.observationsReceived}회. `
    + `예정 촬영 누락 ${counts.missingExpected}회, 분석 결과 대기 ${counts.pending}회, 분석 실패 ${counts.failed}회, `
    + `분석 생략 ${counts.skipped}회, 재석 판독 불가 ${counts.unknownPresence}회, 집계 제외 ${counts.excluded}회, 모순 관찰 ${counts.inconsistent}회입니다.`,
  ["content.supportingFacts.counts"]));
  if (facts.limitations.length > 0) sentences.push(sentence("quality", `확인할 자료 조건: ${sortedUnique(facts.limitations
    .map((reason) => limitations[reason] ?? "일부 관찰의 집계 조건 미확인")).join(", ")}.`, ["facts.limitations"]));
  sentences.push(sentence("quality", facts.quality === "sufficient"
    ? focus.mode === "research" ? "연구 기준의 관찰 범위를 충족한 실험 보고입니다. 실제 학생 성능 검증 결과와는 구분합니다."
      : "설정된 관찰 범위 기준을 충족했습니다. 수치는 사진 관찰 비율이며 실제 학습 시간이나 이해도를 뜻하지 않습니다."
    : "자료가 부족해 하루 전체의 학습 태도를 판단하지 않았습니다. 표시된 구간은 확인된 촬영 시점에 한정됩니다.",
  ["facts.quality", "facts.limitations", "facts.focus.mode"]));
  const supportingFacts = {
    periodMinutes: options.periodMinutes,
    counts: { capturesReceived: counts.capturesReceived, observationsReceived: counts.observationsReceived,
      missingExpected: counts.missingExpected, pending: counts.pending, failed: counts.failed, skipped: counts.skipped,
      unknownPresence: counts.unknownPresence, excluded: counts.excluded, inconsistent: counts.inconsistent },
    absenceRatio: aggregate.absenceRatio,
    undeterminedAbsenceObservations: aggregate.absence.filter((item) => item.disposition === "unknown").length,
    captureCoverage: aggregate.captureCoverage, presenceCoverage: aggregate.presenceCoverage,
    periodMetrics: ranges.map(({ entry, start, end }) => ({ periodKey: entry.periodKey, start, end, metrics: entry.metrics })),
    findings: ordered.map((finding) => ({ ...finding, periodKeys: sortedUnique(finding.periodKeys),
      episodeIds: sortedUnique(finding.episodeIds), evidenceRefs: [...finding.evidenceRefs]
        .sort((a, b) => a.evidenceId.localeCompare(b.evidenceId) || a.contentHash.localeCompare(b.contentHash)) })),
  };
  return { templateVersion: reportTemplateVersion, supportingFacts: structuredClone(supportingFacts),
    summary, findings, highlightedFindingIds: highlighted.map((finding) => finding.findingId),
    sentences, evidenceRefs: evidence(aggregate), priority };
}
