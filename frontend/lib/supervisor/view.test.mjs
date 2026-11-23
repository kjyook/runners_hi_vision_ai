import test from "node:test";
import assert from "node:assert/strict";
import { alertTitle, countByLabel, filterRows, formatMinutes, formatPercent, paginate, showPhoto } from "./view.ts";

const row = (id, over = {}) => ({
  studentId: id, name: `학생 ${id}`, seatLabel: `A-${id}`, sessionState: "ACTIVE", label: "FOCUSED", attention: false,
  status: "FOCUSED", reason: null, focusRate10m: 0.9, lastFrameAt: null, currentStreakSeconds: 0, studyTodaySeconds: 0,
  absenceCountToday: 0, openAlertId: null, ...over,
});

test("몰입률·시간 표시: 데이터 부족은 0% 가 아니라 -", () => {
  assert.equal(formatPercent(0.784), "78%");
  assert.equal(formatPercent(0), "0%");
  assert.equal(formatPercent(null), "-");
  assert.equal(formatMinutes(42 * 60), "42분");
  assert.equal(formatMinutes(6 * 3600 + 20 * 60), "6시간 20분");
  assert.equal(formatMinutes(30), "1분 미만");
  assert.equal(formatMinutes(null), "-");
});

test("알림 제목", () => {
  assert.equal(alertTitle({ alertType: "CHECK_NEEDED", reason: null }), "상태 확인 필요");
  assert.equal(alertTitle({ alertType: "NON_FOCUSED", reason: "ABSENCE" }), "자리 이탈");
  assert.equal(alertTitle({ alertType: "NON_FOCUSED", reason: "PHONE_USAGE" }), "폰 사용 지속");
  assert.equal(alertTitle({ alertType: "NON_FOCUSED", reason: "LYING_DOWN" }), "엎드림 지속");
});

test("상태별 인원·필터·검색은 서버 정렬을 유지", () => {
  const rows = [row(1, { label: "PHONE_USAGE", attention: true, name: "정우성" }), row(2, { name: "김예린" }),
    row(3, { label: "INACTIVE", sessionState: "NONE" }), row(4, { label: null })];
  const c = countByLabel(rows);
  assert.equal(c.ALL, 4);
  assert.equal(c.FOCUSED, 1);
  assert.equal(c.PHONE_USAGE, 1);
  assert.equal(c.CHECK_NEEDED, 0);
  assert.deepEqual(filterRows(rows, "ALL", "").map((r) => r.studentId), [1, 2, 3, 4]);
  assert.deepEqual(filterRows(rows, "PHONE_USAGE", "").map((r) => r.studentId), [1]);
  assert.deepEqual(filterRows(rows, "ALL", "김 예린").map((r) => r.studentId), [2]);
});

test("페이지네이션은 범위를 벗어나면 마지막 페이지", () => {
  const items = Array.from({ length: 26 }, (_, i) => i);
  assert.deepEqual(paginate(items, 1, 12).items.length, 12);
  assert.deepEqual(paginate(items, 3, 12), { page: 3, items: [24, 25] });
  assert.equal(paginate(items, 9, 12).page, 3);
  assert.equal(paginate([], 1, 12).page, 1);
});

test("카메라 사진은 주의 학생 + 최근 2분 저장 이미지일 때만", () => {
  const now = Date.parse("2026-11-22T05:00:00Z");
  assert.equal(showPhoto({ attention: true }, "2026-11-22T04:59:00Z", now), true);
  assert.equal(showPhoto({ attention: true }, "2026-11-22T04:57:00Z", now), false);
  assert.equal(showPhoto({ attention: false }, "2026-11-22T04:59:30Z", now), false);
  assert.equal(showPhoto({ attention: true }, null, now), false);
});
