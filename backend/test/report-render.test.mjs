import test from "node:test";
import assert from "node:assert/strict";
import { aggregateFacility } from "../dist/aggregation/aggregate.js";
import { renderStudentReport, reportTemplateVersion } from "../dist/reports/render.js";
import { aggregationFixture } from "./support/aggregation-fixtures.mjs";
const { structuredClone } = globalThis;

function aggregate(input, studentId = "student-a") {
  const result = aggregateFacility(input);
  assert.equal(result.status, "available", JSON.stringify(result));
  const student = result.students.find((item) => item.studentId === studentId);
  assert.equal(student?.status, "available", JSON.stringify(student));
  return student.aggregate;
}
const render = (input, studentId) => renderStudentReport(aggregate(input, studentId), { periodMinutes: input.policy.periodMinutes });
const text = (report, kind) => report.sentences.filter((item) => kind === undefined || item.kind === kind).map((item) => item.text).join("\n");
function behavior(input, factor, indices) {
  for (const index of indices) input.observations[index].revision.submission.factors[factor] = "yes";
}

test("real aggregation produces item-specific denominators, experimental score and traced stable wording", () => {
  const input = aggregationFixture(Array(5).fill("yes"));
  input.observations[0].revision.submission.factors.reading_or_writing = "unknown";
  const result = render(input);
  assert.equal(result.templateVersion, reportTemplateVersion);
  assert.equal(result.priority, "stable_study_observation");
  assert.match(result.summary, /관찰된 학습 모습은 안정적/);
  assert.match(text(result, "metric"), /재석 여부를 판독할 수 있는 사진 5회 중 5회\(100%\)/);
  assert.match(text(result, "metric"), /읽기·필기 판독이 가능한 사진 4회 중 4회\(100%\)/);
  assert.match(text(result, "focus"), /집중 추정 참고 지수\(실험값\)는 80점/);
  assert.equal(result.sentences[0].kind, "summary");
  const findingIds = new Set(result.findings.map((finding) => finding.findingId));
  assert(result.sentences.every((line) => line.factPaths.length + line.findingIds.length + line.episodeIds.length > 0));
  assert(result.sentences.flatMap((line) => line.findingIds).every((id) => findingIds.has(id)));
});

test("separate repeated periods rank before one prolonged episode and all evidence stays linked", () => {
  const input = aggregationFixture(Array(30).fill("yes"));
  behavior(input, "phone_interaction", [0, 1, 2, 10, 11, 12]);
  behavior(input, "desk_resting", [20, 21, 22, 23, 24]);
  const a = aggregate(input); const report = renderStudentReport(a, { periodMinutes: 10 });
  assert.equal(report.priority, "repeated_across_periods");
  assert.equal(report.findings[0].kind, "repeated_across_periods");
  assert.match(report.findings[0].text, /휴대전화 상호작용이 서로 다른 시간대/);
  assert(report.findings.some((finding) => finding.kind === "single_prolonged" && /한 구간.*엎드린 모습/.test(finding.text)));
  assert.match(text(report, "timeline"), /09:00:00~2026-11-03 09:02:00.*3개 촬영 시점/);
  assert.match(text(report, "action"), /학습 목적의 휴대전화 사용인지/);
  assert.match(text(report, "action"), /휴식·졸음 여부/);
  assert.doesNotMatch(text(report), /분 수면|시간 수면|공부하지|불성실|평소/);
  const episodeIds = new Set(a.facts.episodes.map((episode) => episode.episodeId));
  assert(report.sentences.flatMap((line) => line.episodeIds).every((id) => episodeIds.has(id)));
  const refs = new Set(a.findings.flatMap((finding) => finding.evidenceRefs).map((ref) => JSON.stringify(ref)));
  assert([...refs].every((ref) => report.evidenceRefs.some((candidate) => JSON.stringify(candidate) === ref)));
});

test("only three reasons are highlighted while the structured report preserves every finding", () => {
  const input = aggregationFixture(Array(10).fill("yes"));
  behavior(input, "phone_interaction", [0, 1, 2, 5, 6, 7]);
  behavior(input, "desk_resting", [0, 1, 2, 5, 6, 7]);
  const a = aggregate(input); assert.equal(a.findings.length, 4);
  const report = renderStudentReport(a, { periodMinutes: 10 });
  assert.equal(report.highlightedFindingIds.length, 3); assert.equal(report.findings.length, 4);
  assert.equal(report.sentences.filter((line) => line.kind === "finding").length, 3);
  assert.deepEqual(new Set(report.findings.map((finding) => finding.findingId)), new Set(a.findings.map((finding) => finding.findingId)));
});

test("limited whole-day data coexist with a bounded observed management reason", () => {
  const input = aggregationFixture([...Array(5).fill("yes"), ...Array(20).fill("missing")]);
  behavior(input, "desk_resting", [0, 1, 2]);
  const report = render(input);
  assert.equal(report.priority, "single_prolonged");
  assert.match(report.summary, /한 구간/); assert.match(report.summary, /자료가 부족해 하루 종합 판단은 유보/);
  assert.match(text(report, "quality"), /예정 촬영 누락 20회/);
  assert.match(text(report, "focus"), /산출하지 않았습니다/);
  assert.doesNotMatch(text(report), /학습 모습은 안정적/);
});

test("head down, absent reading or a low focus value never create a negative management verdict", () => {
  const input = aggregationFixture(Array(5).fill("yes"));
  for (const item of input.observations) {
    item.revision.submission.factors.head_down = "yes";
    item.revision.submission.factors.reading_or_writing = "no";
    item.revision.submission.focus.calibratedScore = 0.05;
  }
  const report = render(input);
  assert.equal(report.priority, "observation_only"); assert.equal(report.findings.length, 0);
  assert.match(text(report, "focus"), /5점/);
  assert.doesNotMatch(report.summary, /확인이 필요|불성실|불량|안정적/);
  assert.equal(text(report, "action"), "시간대별 관찰과 근거 사진을 함께 확인해 주세요.");
});

test("unknown telephone observations do not become a stable study statement", () => {
  const input = aggregationFixture(Array(5).fill("yes"));
  for (const item of input.observations) item.revision.submission.factors.phone_interaction = "unknown";
  const report = render(input);
  assert.equal(report.priority, "observation_only"); assert.doesNotMatch(report.summary, /안정적/);
  assert.match(text(report, "metric"), /휴대전화 상호작용 비율은 판독 가능한 사진이 없어/);
});

test("not-started, active without results, unresolved and end-unknown have distinct summaries", () => {
  const input = aggregationFixture(Array(5).fill("yes"));
  assert.match(render(input, "student-b").summary, /학습 시작 기록이 없어/);
  input.observations = [];
  assert.match(render(input).summary, /학습 기록은 있으나 분석 결과가 없어/);
  input.sessions.status = "unavailable";
  assert.match(render(input).summary, /학습 구간을 확인할 수 없어/);
  input.sessions.status = "available"; input.sessions.events.pop();
  assert.match(render(input).summary, /학습 종료가 확인되지 않아/);
});

test("zero denominators and unverified model quality never render zero-focus or positive judgment", () => {
  const input = aggregationFixture(["unknown", "unknown"]); input.policy.modelQuality = "unverified";
  input.policy.qualityEvidenceRef = null;
  const report = render(input);
  assert.match(text(report, "metric"), /판독 가능한 사진이 없어 산출하지 않았습니다/);
  assert.match(text(report, "focus"), /분석 품질 미검증/);
  assert.doesNotMatch(text(report), /NaN|Infinity|0점|학습 모습은 안정적/);
});

test("graced short absences remain visible without cumulative penalty or a management claim", () => {
  const input = aggregationFixture(Array.from({ length: 3 }, () => [...Array(5).fill("yes"), ...Array(10).fill("no")]).flat());
  const report = render(input);
  assert.match(text(report, "metric"), /자리비움으로 분류된 관찰은 재석 여부를 판독한 사진 45회 중 30회\(66.7%\)/);
  assert.match(text(report, "focus"), /30회는 점수 유예 대상이고, 0회는 유예 초과 대상/);
  assert.equal(report.findings.some((finding) => finding.kind === "repeated_across_periods"), false);
  assert.match(text(report, "timeline"), /10개 촬영 시점에서 자리비움으로 분류된 관찰/);
  assert.doesNotMatch(text(report), /30분 이석|30분 자리비움/);
});

test("rendering is order-independent, leaves frozen inputs intact and returns detached evidence", () => {
  const input = aggregationFixture(Array(30).fill("yes"));
  behavior(input, "phone_interaction", [0, 1, 2, 10, 11, 12]); behavior(input, "desk_resting", [20, 21, 22]);
  const a = aggregate(input); const before = structuredClone(a);
  const freeze = (value) => { if (value && typeof value === "object") { Object.values(value).forEach(freeze); Object.freeze(value); } return value; };
  const original = renderStudentReport(freeze(a), { periodMinutes: 10 });
  assert.deepEqual(a, before);
  const shuffled = structuredClone(before);
  shuffled.findings.reverse(); shuffled.facts.episodes.reverse(); shuffled.periodMetrics.reverse();
  for (const finding of shuffled.findings) { finding.episodeIds.reverse(); finding.evidenceRefs.reverse(); }
  for (const episode of shuffled.facts.episodes) episode.evidenceRefs.reverse();
  assert.deepEqual(renderStudentReport(shuffled, { periodMinutes: 10 }), original);
  original.evidenceRefs[0].contentHash = "different";
  assert.deepEqual(a, before);
});

test("explicit period context creates exact clipped ranges and rejects malformed ordinals or missing settings", () => {
  const a = aggregate(aggregationFixture(Array(25).fill("yes")));
  const report = renderStudentReport(a, { periodMinutes: 10 });
  assert.match(text(report, "timeline"), /09:20:00~2026-11-03 09:25:00\(종료 시각 제외, 한국 시간\)/);
  for (const periodMinutes of [0, -1, 0.5, Number.NaN, Number.MAX_SAFE_INTEGER])
    assert.throws(() => renderStudentReport(a, { periodMinutes }), /invalid_report_period_context/);
  for (const key of ["2026-11-02:period:0", "2026-11-03:period:-1", "2026-11-03:period:99", "2026-11-03:period:01", "2026-11-03:period:1.5"]) {
    const invalid = structuredClone(a); invalid.periodMetrics[0].periodKey = key;
    assert.throws(() => renderStudentReport(invalid, { periodMinutes: 10 }), /invalid_report_period_context/);
  }
  const duplicate = structuredClone(a); duplicate.periodMetrics.push(structuredClone(duplicate.periodMetrics[0]));
  assert.throws(() => renderStudentReport(duplicate, { periodMinutes: 10 }), /invalid_report_period_context/);
});

test("Korean timeline preserves date crossing and does not describe observed spans as continuous study", () => {
  const input = aggregationFixture(Array(60).fill("yes")); input.policy.periodMinutes = 45;
  const shift = (value) => {
    if (typeof value === "string" && /^\d{4}-\d\d-\d\dT.*Z$/.test(value)) return new Date(Date.parse(value) + 14.5 * 3600000).toISOString();
    if (Array.isArray(value)) return value.map(shift);
    if (value && typeof value === "object") return Object.fromEntries(Object.entries(value).map(([key, child]) => [key, shift(child)]));
    return value;
  };
  const report = render(shift(input));
  assert.match(text(report, "timeline"), /2026-11-03 23:30:00~2026-11-04 00:15:00/);
  assert.match(text(report, "timeline"), /2026-11-04 00:15:00~2026-11-04 00:30:00/);
  assert.doesNotMatch(text(report), /분 학습|시간 학습|분 공부|연속 학습/);
});

test("incomplete absence continuity is disclosed without pretending every absence received grace", () => {
  const states = Array(25).fill("no"); states[5] = "missing";
  const report = render(aggregationFixture(states));
  assert.match(text(report, "focus"), /19회는 유예 적용 여부를 확인할 수 없습니다/);
  assert.match(text(report, "focus"), /산출하지 않았습니다/);
});

test("stale stable wording is withheld when aggregate quality is limited and internal versions stay out of prose", () => {
  const input = aggregationFixture(Array(5).fill("yes")); const a = aggregate(input);
  assert(a.findings.some((finding) => finding.reason === "stable_study_observation"));
  a.facts.quality = "limited"; a.facts.limitations = ["automatic_pause_observation_gap", "future_internal_reason"];
  const report = renderStudentReport(a, { periodMinutes: 10 });
  assert.equal(report.priority, "limited_observation"); assert.doesNotMatch(text(report), /학습 모습은 안정적/);
  assert.match(text(report, "quality"), /자동 중단 구간의 관찰 부족/);
  assert.doesNotMatch(text(report), /future_internal_reason|fixture-|test-|[a-f0-9]{64}/);
  assert.equal(report.findings.length, a.findings.length);
});
