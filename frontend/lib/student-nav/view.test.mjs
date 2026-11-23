import assert from "node:assert/strict";
import test from "node:test";
import {
  addDays, addMonths, etaText, formatClock, formatDateLabel, formatDeltaPoints, formatDuration, formatHm, formatPercent,
  mondayOf, progressText, todayKst,
} from "./view.ts";

test("비율·차이·시간 표시는 데이터 부족을 0 으로 바꾸지 않는다", () => {
  assert.equal(formatPercent(0.857), "86%");
  assert.equal(formatPercent(null), "-");
  assert.equal(formatDeltaPoints(0.12), "+12%p");
  assert.equal(formatDeltaPoints(-0.034), "-3%p");
  assert.equal(formatDeltaPoints(null), "-");
  assert.equal(formatDuration(0), "0분");
  assert.equal(formatDuration(2100), "35분");
  assert.equal(formatDuration(3600), "1시간");
  assert.equal(formatDuration(22800), "6시간 20분");
  assert.equal(formatDuration(null), "-");
  assert.equal(formatClock(22800), "06:20");
});

test("날짜 계산은 서울 기준 달력으로 한다", () => {
  assert.equal(todayKst(new Date("2026-11-22T15:30:00Z")), "2026-11-23", "UTC 15:30 = 서울 다음날 00:30");
  assert.equal(formatHm("2026-11-22T11:05:00Z"), "20:05");
  assert.equal(addDays("2026-11-30", 1), "2026-12-01");
  assert.equal(mondayOf("2026-11-22"), "2026-11-16", "일요일 → 그 주 월요일");
  assert.equal(mondayOf("2026-11-23"), "2026-11-23");
  assert.equal(addMonths("2026-12", 1), "2027-01");
  assert.equal(formatDateLabel("2026-11-22"), "2026. 11. 22. (일)");
});

test("진도·예상 시간 문구", () => {
  assert.equal(progressText(12, 30, "PROBLEM"), "12 / 30 문제");
  assert.equal(progressText(0, null, null), "목표 수량 없음");
  assert.equal(etaText(2760, 2640, 3000), "약 46분 (44분~50분)");
  assert.equal(etaText(2700, 2700, 2700), "약 45분");
  assert.equal(etaText(null, null, null), "추정 불가");
});

test("시간대별 몰입도는 3분류로 묶는다", async () => {
  const { focusGroupOf } = await import("./view.ts");
  assert.equal(focusGroupOf("FOCUSED"), "FOCUS");
  assert.equal(focusGroupOf("UNDETERMINED"), "SUSPECT");
  assert.equal(focusGroupOf("PHONE_USAGE"), "NONFOCUS");
  assert.equal(focusGroupOf("LYING_DOWN"), "NONFOCUS");
  assert.equal(focusGroupOf("ABSENCE"), "NONFOCUS");
  assert.equal(focusGroupOf(null), null);
});
