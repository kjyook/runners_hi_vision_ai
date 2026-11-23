import test from "node:test";
import assert from "node:assert/strict";
import { applyAlertMessage, applySnapshot, applyStatusMessage, countGroups, groupStudents, mergeAlerts, openAlertCount } from "./store.ts";
import { encodeFrame, parseFrames, StompClient } from "./stomp.ts";
import { formatConfidence, formatDuration, formatKstTime, formatScore } from "./format.ts";
import { createSupervisorApi, supervisorWsUrl } from "./api.ts";

const student = (id, over = {}) => ({
  studentId: id, name: `학생 ${id}`, seatLabel: `A-${String(id).padStart(2, "0")}`, sessionId: `s-${id}`, sessionState: "ACTIVE",
  category: "FOCUSED", checkReason: null, status: "FOCUSED", reason: null, statusChangedAt: null, reasonStartedAt: null, durationSeconds: null,
  lastFrameAt: null, lastReceivedAt: null, openAlertId: null, nonFocusScore: null, ...over,
});
const T = (s) => new Date(Date.UTC(2026, 10, 4, 5, 30, s)).toISOString();

test("스냅샷 후 메시지 병합, 오래된 메시지·모르는 학생 무시", () => {
  let table = applySnapshot(new Map(), [student(101), student(102)], T(10));
  table = applyStatusMessage(table, { ...student(102, { status: "NON_FOCUSED", reason: "PHONE_USAGE" }), type: "STUDENT_STATUS", eventId: "e1", occurredAt: T(20) });
  assert.equal(table.get(102).student.status, "NON_FOCUSED");
  assert.equal("type" in table.get(102).student, false);

  const stale = applyStatusMessage(table, { ...student(102, { status: "FOCUSED" }), type: "STUDENT_STATUS", eventId: "e0", occurredAt: T(5) });
  assert.equal(stale.get(102).student.status, "NON_FOCUSED");

  const unknown = applyStatusMessage(table, { ...student(999), type: "STUDENT_STATUS", eventId: "e2", occurredAt: T(30) });
  assert.equal(unknown, table);
  assert.equal(unknown.has(999), false);

  // 메시지보다 이른 스냅샷이 늦게 도착해도 최신 메시지를 덮지 않음
  const older = applySnapshot(table, [student(101), student(102)], T(15));
  assert.equal(older.get(102).student.status, "NON_FOCUSED");
  // 더 최신 스냅샷은 기준이 됨
  const newer = applySnapshot(table, [student(101), student(102, { status: "SUSPECTED" })], T(40));
  assert.equal(newer.get(102).student.status, "SUSPECTED");
});

test("3분류 묶음: 비몰입 → 확인 필요(의심+카메라) → 몰입, 세션 없음은 분류 밖, 점수 null 이어도 동작", () => {
  const table = applySnapshot(new Map(), [
    student(101), student(102, { status: "NON_FOCUSED", category: "NON_FOCUSED" }),
    student(103, { status: "SUSPECTED", category: "CHECK_NEEDED", checkReason: "SUSPECTED_BEHAVIOR" }),
    student(104, { status: "CHECK_REQUIRED", category: "CHECK_NEEDED", checkReason: "CAMERA_OR_CONNECTION" }),
    student(105, { sessionState: "NONE", status: null, category: null, sessionId: null }),
    student(106, { sessionState: "PAUSED", category: null }),
  ], T(0));
  const groups = groupStudents(table);
  assert.deepEqual(groups.map((g) => g.key), ["NON_FOCUSED", "CHECK_NEEDED", "FOCUSED", "INACTIVE"]);
  assert.deepEqual(groups.map((g) => g.students.map((s) => s.studentId)), [[102], [103, 104], [101], [105, 106]]);
  assert.equal(countGroups(table).CHECK_NEEDED, 2);
  assert.equal(countGroups(table).INACTIVE, 2);
});

test("알림: 신규 1회, 확인 처리 반영, 확인 상태를 되돌리지 않음", () => {
  const a = { alertId: 1, eventId: 10, studentId: 102, studentName: "학생 102", seatLabel: null, sessionId: "s", reason: "PHONE_USAGE", message: "m", occurredAt: T(0), evidenceImageRefs: [], acknowledged: false, acknowledgedAt: null };
  let r = applyAlertMessage([], { ...a, type: "ALERT_RAISED", messageId: "m1" });
  assert.equal(r.isNew, true);
  r = applyAlertMessage(r.alerts, { ...a, type: "ALERT_RAISED", messageId: "m2" });
  assert.equal(r.isNew, false);
  assert.equal(r.alerts.length, 1);
  r = applyAlertMessage(r.alerts, { ...a, acknowledged: true, acknowledgedAt: T(9), type: "ALERT_ACKNOWLEDGED", messageId: "m3" });
  assert.equal(openAlertCount(r.alerts), 0);
  const back = mergeAlerts(r.alerts, [a]);
  assert.equal(back[0].acknowledged, true);
  const two = mergeAlerts(back, [{ ...a, alertId: 2, occurredAt: T(30) }]);
  assert.deepEqual(two.map((x) => x.alertId), [2, 1]);
});

test("STOMP 프레임 인코딩/파싱, heart-beat·분할 수신", () => {
  const f = encodeFrame("SUBSCRIBE", { id: "sub-0", destination: "/topic/institutions/1/students" });
  assert.equal(f, "SUBSCRIBE\nid:sub-0\ndestination:/topic/institutions/1/students\n\n\u0000");
  const msg = "MESSAGE\nsubscription:sub-0\ncontent-type:application/json\n\n{\"a\":1}\u0000";
  const part = parseFrames("\n" + msg.slice(0, 20));
  assert.equal(part.frames.length, 0);
  const done = parseFrames(part.rest + msg.slice(20) + "\n\nCONNECTED\nversion:1.2\n\n\u0000");
  assert.equal(done.frames.length, 2);
  assert.equal(done.frames[0].body, "{\"a\":1}");
  assert.equal(done.frames[0].headers.subscription, "sub-0");
  assert.equal(done.frames[1].command, "CONNECTED");
  assert.equal(parseFrames("ERROR\nmessage:a\\cb\n\n\u0000").frames[0].headers.message, "a:b");
});

class FakeSocket {
  static all = [];
  readyState = 0; sent = []; onopen = null; onmessage = null; onclose = null; onerror = null;
  constructor(url) { this.url = url; FakeSocket.all.push(this); }
  send(d) { this.sent.push(d); }
  close() { this.onclose?.({}); }
  serverSend(d) { this.onmessage?.({ data: d }); }
}

test("STOMP 클라이언트: 인증 헤더, 구독, 메시지, 재연결 시 재구독", () => {
  FakeSocket.all = [];
  const timers = [];
  const states = [];
  let connectedCount = 0;
  const client = new StompClient({
    url: "ws://x/ws", connectHeaders: { Authorization: "Bearer t" }, createSocket: (u) => new FakeSocket(u),
    heartbeatMs: 0, setTimer: (fn, ms) => { timers.push({ fn, ms }); return timers.length; }, clearTimer: () => {},
    onStateChange: (s) => states.push(s), onConnected: () => { connectedCount += 1; },
  });
  const got = [];
  client.subscribe("/topic/institutions/1/alerts", (body) => got.push(JSON.parse(body)));
  client.activate();
  const s1 = FakeSocket.all[0];
  s1.onopen({});
  assert.match(s1.sent[0], /^CONNECT\n/);
  assert.match(s1.sent[0], /Authorization:Bearer t/);
  s1.serverSend("CONNECTED\nversion:1.2\n\n\u0000");
  assert.match(s1.sent[1], /^SUBSCRIBE\nid:sub-0\ndestination:\/topic\/institutions\/1\/alerts/);
  s1.serverSend("MESSAGE\nsubscription:sub-0\n\n{\"alertId\":5}\u0000");
  assert.deepEqual(got, [{ alertId: 5 }]);

  s1.close(); // 연결 끊김 → 재연결 예약
  assert.equal(states.at(-1), "reconnecting");
  assert.equal(timers.at(-1).ms, 1000);
  timers.at(-1).fn();
  const s2 = FakeSocket.all[1];
  s2.onopen({});
  s2.serverSend("CONNECTED\nversion:1.2\n\n\u0000");
  assert.match(s2.sent[1], /^SUBSCRIBE\nid:sub-0/);
  assert.equal(connectedCount, 2, "재연결 시 HTTP 재동기화 트리거");

  client.deactivate();
  assert.equal(states.at(-1), "closed");
  assert.equal(FakeSocket.all.length, 2);
});

test("표시 형식", () => {
  assert.equal(formatDuration(0), "0초");
  assert.equal(formatDuration(60), "1분");
  assert.equal(formatDuration(185), "3분 5초");
  assert.equal(formatDuration(null), "-");
  assert.equal(formatScore(null), "집계 전");
  assert.equal(formatScore(72.345), "72.3");
  assert.equal(formatKstTime("2026-11-04T05:30:00Z"), "14:30:00");
});

test("API 클라이언트: 인증 헤더, 이미지 404 는 null, 서버 경로만 요청", async () => {
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({ url, init });
    if (url.includes("/images/")) return new globalThis.Response("", { status: 404 });
    if (url.endsWith("/acknowledge")) return new globalThis.Response(JSON.stringify({ code: "NOT_FOUND", message: "알림을(를) 찾을 수 없습니다." }), { status: 404 });
    return new globalThis.Response(JSON.stringify({ serverTime: T(0), institutionId: 1, students: [] }), { status: 200 });
  };
  const api = createSupervisorApi("http://api.test", "tok", fetchImpl);
  const list = await api.students();
  assert.equal(list.institutionId, 1);
  assert.equal(calls[0].init.headers.Authorization, "Bearer tok");
  assert.equal(calls[0].url, "http://api.test/api/supervisor/students");
  assert.equal(await api.image("/api/supervisor/events/3/images/START"), null);
  assert.equal(await api.image("https://evil.example/x.png"), null);
  assert.equal(await api.image("/api/vision/frames/x"), null);
  assert.equal(calls.length, 2);
  await assert.rejects(api.acknowledge(9), (e) => e.status === 404 && e.code === "NOT_FOUND");
  assert.equal(supervisorWsUrl("http://127.0.0.1:8080"), "ws://127.0.0.1:8080/ws");
  assert.equal(supervisorWsUrl("https://a.example"), "wss://a.example/ws");
});

test("AI 신뢰값은 백분율로, 없으면 - (SPEC-015 v2)", () => {
  assert.equal(formatConfidence(0.873), "87%");
  assert.equal(formatConfidence(1), "100%");
  assert.equal(formatConfidence(0), "0%");
  assert.equal(formatConfidence(null), "-");
  assert.equal(formatConfidence(undefined), "-");
});
