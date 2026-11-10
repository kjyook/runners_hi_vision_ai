import test from "node:test";
import assert from "node:assert/strict";
import { UploadQueue } from "./capture.ts";
import { StudentApiError } from "./api.ts";

// 업로드 대기열 동시성 회귀 테스트: 전송 중 enqueue·overflow·실패가 다른 프레임을 지우거나 중복 전송하지 않아야 한다.

const frame = (id) => ({ metadata: { studentId: 1, sessionId: "s", frameId: id, capturedAt: "t" }, image: null });
const ok = (id) => ({ frameId: id, result: "ACCEPTED", imageRef: null, imageStored: false });

/** 호출마다 수동으로 끝낼 수 있는 send. 동시에 몇 개가 실행 중인지 기록한다. */
function controlledSend() {
  const calls = [];
  let active = 0;
  let maxActive = 0;
  const send = (f) => new Promise((resolve, reject) => {
    active += 1;
    maxActive = Math.max(maxActive, active);
    calls.push({
      id: f.metadata.frameId,
      ok: () => { active -= 1; resolve(ok(f.metadata.frameId)); },
      fail: (retryable = true) => { active -= 1; reject(new StudentApiError("x", retryable ? 503 : 400, retryable)); },
    });
  });
  return { send, calls, get maxActive() { return maxActive; } };
}

const tick = () => new Promise((r) => globalThis.setImmediate(r));

test("용량 2: A 전송 중 C 추가 → A 는 전송 중이라 밀려나지 않고, A 완료 후 B·C 가 순서대로 전송된다", async () => {
  const ctl = controlledSend();
  const events = [];
  const q = new UploadQueue(ctl.send, (e) => events.push(`${e.kind}:${e.frame.metadata.frameId}`), 2);
  q.enqueue(frame("A"));
  q.enqueue(frame("B"));
  const running = q.flush();
  await tick();
  assert.deepEqual(ctl.calls.map((c) => c.id), ["A"]);
  q.enqueue(frame("C")); // 대기열(B) + C = 2 → 용량 이내, A 는 대기열 밖(전송 중)
  assert.equal(q.size, 3, "전송 중 A + 대기 B·C");
  assert.ok(!events.some((e) => e.startsWith("dropped")), "아무것도 버리지 않음");
  ctl.calls[0].ok();
  await tick();
  assert.deepEqual(ctl.calls.map((c) => c.id), ["A", "B"]);
  ctl.calls[1].ok();
  await tick();
  ctl.calls[2].ok();
  await running;
  assert.deepEqual(ctl.calls.map((c) => c.id), ["A", "B", "C"], "B 유실 없음, 중복 없음");
  assert.deepEqual(events, ["sent:A", "sent:B", "sent:C"]);
  assert.equal(q.size, 0);
});

test("용량 초과 시 대기열의 가장 오래된 프레임만 버리고 전송 중 프레임은 지키며, 완료 후 엉뚱한 프레임을 지우지 않는다", async () => {
  const ctl = controlledSend();
  const events = [];
  const q = new UploadQueue(ctl.send, (e) => events.push(`${e.kind}:${e.frame.metadata.frameId}`), 2);
  q.enqueue(frame("A"));
  q.enqueue(frame("B"));
  const running = q.flush();
  await tick();
  q.enqueue(frame("C"));
  q.enqueue(frame("D")); // 대기 B,C,D → 용량 2 초과: 가장 오래된 대기 B 를 버림(기존 overflow 정책)
  assert.deepEqual(events, ["dropped:B"]);
  ctl.calls[0].ok();
  await tick();
  ctl.calls[1].ok();
  await tick();
  ctl.calls[2].ok();
  await running;
  assert.deepEqual(ctl.calls.map((c) => c.id), ["A", "C", "D"]);
  assert.deepEqual(events, ["dropped:B", "sent:A", "sent:C", "sent:D"]);
});

test("업로드 실패 중 새 프레임 추가 → 실패한 프레임이 그대로 다음 재시도 대상이고 다른 프레임은 삭제되지 않는다", async () => {
  const ctl = controlledSend();
  const events = [];
  const q = new UploadQueue(ctl.send, (e) => events.push(`${e.kind}:${e.frame.metadata.frameId}`), 2);
  q.enqueue(frame("A"));
  q.enqueue(frame("B"));
  const first = q.flush();
  await tick();
  q.enqueue(frame("C"));
  ctl.calls[0].fail(true); // 네트워크 오류 → 재시도 대상 유지, 이번 flush 는 멈춤(순서 유지)
  await first;
  assert.deepEqual(events, ["retry:A"]);
  assert.equal(q.size, 3, "A(재시도 대기) + B + C");

  const second = q.flush();
  await tick();
  assert.equal(ctl.calls[1].id, "A", "같은 프레임부터 다시 보냄");
  q.enqueue(frame("D")); // 대기 B,C,D → B 만 버려짐(재시도 중인 A 는 대상 아님)
  ctl.calls[1].fail(false); // 4xx → A 를 버림(기존 정책)
  await tick();
  assert.equal(ctl.calls[2].id, "C");
  ctl.calls[2].ok();
  await tick();
  ctl.calls[3].ok();
  await second;
  assert.deepEqual(ctl.calls.map((c) => c.id), ["A", "A", "C", "D"]);
  assert.deepEqual(events, ["retry:A", "dropped:B", "dropped:A", "sent:C", "sent:D"]);
  assert.equal(q.size, 0);
});

test("연속 enqueue 에서 대기열 용량을 넘지 않는다", () => {
  const dropped = [];
  const q = new UploadQueue(async (f) => ok(f.metadata.frameId), (e) => e.kind === "dropped" && dropped.push(e.frame.metadata.frameId), 3);
  for (const id of ["1", "2", "3", "4", "5", "6"]) q.enqueue(frame(id));
  assert.equal(q.size, 3);
  assert.deepEqual(dropped, ["1", "2", "3"]);
});

test("flush 를 여러 번 호출해도 send 는 동시에 하나만 실행되고 중복·유실이 없다", async () => {
  const ctl = controlledSend();
  const q = new UploadQueue(ctl.send, () => {}, 10);
  q.enqueue(frame("A"));
  q.enqueue(frame("B"));
  const p1 = q.flush();
  const p2 = q.flush();
  const p3 = q.flush();
  await tick();
  assert.equal(ctl.calls.length, 1);
  q.enqueue(frame("C"));
  void q.flush();
  for (let i = 0; i < 3; i++) {
    await tick();
    ctl.calls[i].ok();
  }
  await Promise.all([p1, p2, p3]);
  assert.equal(ctl.maxActive, 1, "동시 전송 없음");
  assert.deepEqual(ctl.calls.map((c) => c.id), ["A", "B", "C"]);
});

test("재시도 한도에 닿으면 버리고 다음 프레임으로 넘어간다(기존 정책 유지)", async () => {
  const sent = [];
  const events = [];
  let attemptsA = 0;
  const q = new UploadQueue(async (f) => {
    if (f.metadata.frameId === "A") { attemptsA += 1; throw new StudentApiError("down", 503, true); }
    sent.push(f.metadata.frameId);
    return ok(f.metadata.frameId);
  }, (e) => events.push(`${e.kind}:${e.frame.metadata.frameId}`), 5, 2);
  q.enqueue(frame("A"));
  q.enqueue(frame("B"));
  await q.flush();
  await q.flush();
  assert.equal(attemptsA, 2);
  assert.deepEqual(sent, ["B"]);
  assert.deepEqual(events, ["retry:A", "dropped:A", "sent:B"]);
});
