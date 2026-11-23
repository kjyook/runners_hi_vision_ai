import test from "node:test";
import assert from "node:assert/strict";
import { buildMetadata, frameIdOf, isoWithOffset, newSessionId, shouldAttachImage, UploadQueue } from "./capture.ts";
import { createManualAnalyzer, DEFAULT_CATEGORIES } from "./analyzer.ts";
import { createStudentApi, StudentApiError } from "./api.ts";

test("세션·프레임 ID 와 캡처 시각 형식", () => {
  const sid = newSessionId(101, 1_700_000_000_000);
  assert.match(sid, /^web-101-[0-9a-z]+$/);
  assert.equal(frameIdOf(sid, 7), `${sid}-000007`);
  assert.match(isoWithOffset(new Date()), /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}[+-]\d{2}:\d{2}$/);
  const ok = buildMetadata({ studentId: 101, sessionId: sid, frameId: "f", capturedAt: new Date(), categories: DEFAULT_CATEGORIES });
  assert.equal(ok.frameStatus, "OK");
  assert.deepEqual(ok.categories, DEFAULT_CATEGORIES);
  const na = buildMetadata({ studentId: 101, sessionId: sid, frameId: "f", capturedAt: new Date(), categories: null });
  assert.equal(na.frameStatus, "UNAVAILABLE");
  assert.equal("categories" in na, false);
});

test("수동 분석기는 현재 체크 값을 복사해 돌려준다", async () => {
  let state = { ...DEFAULT_CATEGORIES, phoneUsage: true };
  const a = createManualAnalyzer(() => state);
  const r = await a.analyze(new globalThis.Blob(["x"]));
  state = { ...state, phoneUsage: false };
  assert.equal(r.phoneUsage, true);
});

const frame = (id) => ({ metadata: { studentId: 1, sessionId: "s", frameId: id, capturedAt: "t" }, image: null });

test("전송 대기열: 순서 유지, 네트워크 오류는 멈췄다가 같은 프레임부터 재시도, 4xx 는 버림", async () => {
  const sent = [];
  const events = [];
  let failNext = 1;
  const q = new UploadQueue(async (f) => {
    if (f.metadata.frameId === "b" && failNext-- > 0) throw new StudentApiError("offline", 0, true);
    if (f.metadata.frameId === "bad") throw new StudentApiError("잘못된 요청", 400, false);
    sent.push(f.metadata.frameId);
    return { frameId: f.metadata.frameId, result: "ACCEPTED", imageRef: null, imageStored: false };
  }, (e) => events.push(e.kind));
  q.enqueue(frame("a")); q.enqueue(frame("b")); q.enqueue(frame("bad")); q.enqueue(frame("c"));
  await q.flush();
  assert.deepEqual(sent, ["a"]);
  assert.equal(q.size, 3);
  await q.flush();
  assert.deepEqual(sent, ["a", "b", "c"]);
  assert.equal(q.size, 0);
  assert.deepEqual(events, ["sent", "retry", "sent", "dropped", "sent"]);
});

test("전송 대기열: 넘치면 오래된 것부터 버림, 재시도 한도", async () => {
  const dropped = [];
  const q = new UploadQueue(async () => { throw new Error("down"); }, (e) => e.kind === "dropped" && dropped.push(e.frame.metadata.frameId), 2, 2);
  q.enqueue(frame("1")); q.enqueue(frame("2")); q.enqueue(frame("3"));
  assert.deepEqual(dropped, ["1"]);
  await q.flush(); await q.flush();
  assert.deepEqual(dropped, ["1", "2"]);
});

test("학생 API: multipart 전송·인증 헤더·오류 구분", async () => {
  const calls = [];
  const api = createStudentApi("http://api.test", "tok", async (url, init) => {
    calls.push({ url, init });
    if (url.endsWith("/api/vision/frames")) return new globalThis.Response(JSON.stringify({ frameId: "f", result: "ACCEPTED", imageRef: "img_1", imageStored: true }), { status: 202 });
    if (url.includes("/sessions/")) return new globalThis.Response(JSON.stringify({ code: "NOT_FOUND", message: "세션을(를) 찾을 수 없습니다." }), { status: 404 });
    return new globalThis.Response("", { status: 503 });
  });
  const r = await api.sendFrame({ studentId: 1, sessionId: "s", frameId: "f", capturedAt: "t" }, new globalThis.Blob(["jpg"], { type: "image/jpeg" }));
  assert.equal(r.imageStored, true);
  assert.equal(calls[0].init.headers.Authorization, "Bearer tok");
  const form = calls[0].init.body;
  assert.ok(form instanceof globalThis.FormData);
  assert.equal(JSON.parse(await form.get("metadata").text()).frameId, "f");
  assert.ok(form.get("image"));
  await assert.rejects(api.updateSession("s", "PAUSED"), (e) => e.status === 404 && e.retryable === false);
  await assert.rejects(api.me(), (e) => e.status === 503 && e.retryable === true);
});

test("분석기가 unknown·신뢰값을 돌려주면 그대로 metadata 에 담는다 (SPEC-014 v2)", () => {
  const categories = {
    presence: { value: true, confidence: 0.98 }, lyingDown: false, phoneUsage: { value: "unknown", confidence: 0.4 },
    headDown: "unknown", handVisible: true,
  };
  const meta = buildMetadata({ studentId: 101, sessionId: "s", frameId: "f", capturedAt: new Date(), categories });
  assert.equal(meta.frameStatus, "OK");
  assert.deepEqual(meta.categories, categories);
});

test("평소 프레임은 이미지 없이, 행동 감지·판단 불가 프레임만 이미지를 붙인다 (SPEC-014 v4)", () => {
  const normal = { presence: true, lyingDown: false, phoneUsage: false, headDown: false, handVisible: true };
  assert.equal(shouldAttachImage(normal), false);
  assert.equal(shouldAttachImage({ ...normal, headDown: true }), false, "고개 숙임은 판정에 쓰지 않음");
  assert.equal(shouldAttachImage({ ...normal, presence: false }), true);
  assert.equal(shouldAttachImage({ ...normal, lyingDown: true }), true);
  assert.equal(shouldAttachImage({ ...normal, phoneUsage: { value: true, confidence: 0.9 } }), true);
  assert.equal(shouldAttachImage({ ...normal, handVisible: false }), true, "손 미검출(애매)");
  assert.equal(shouldAttachImage({ ...normal, phoneUsage: "unknown" }), true, "판단 불가");
  assert.equal(shouldAttachImage({ ...normal, presence: { value: true, confidence: 0.6 } }), false);
});
