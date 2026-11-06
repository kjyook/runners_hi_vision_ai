#!/usr/bin/env node
// 개발용 Vision 프레임 시뮬레이터 (의존성 없음, Node 18+).
// 실제 AI·학생 데이터가 아니다. 감독관 화면의 흐름을 확인하기 위한 가상 입력이다.
//
//   node scripts/simulate-frames.mjs [--api http://127.0.0.1:8080] [--token dev-ingest-a] [--speed 20] [--frames 60]
//
// --speed 20 이면 실제 1초마다 캡처 시각이 20초씩 진행한다(20초 간격 캡처를 20배속 재생).
// 캡처 시각은 "현재 - 전체 재생 길이" 에서 시작해 현재 시각을 넘지 않는다.

const args = Object.fromEntries(
  process.argv.slice(2).reduce((acc, cur, i, all) => (cur.startsWith("--") ? [...acc, [cur.slice(2), all[i + 1]]] : acc), []),
);
const API = args.api ?? "http://127.0.0.1:8080";
const TOKEN = args.token ?? "dev-ingest-a";
const SPEED = Number(args.speed ?? 20);
const FRAMES = Number(args.frames ?? 60);
const INTERVAL_S = 20;

const N = { presence: true, lyingDown: false, phoneUsage: false, headDown: false, handVisible: true };
const WRITING = { ...N, headDown: true };
const PHONE = { ...N, phoneUsage: true, headDown: true };
const LYING = { ...N, lyingDown: true, headDown: true, handVisible: false };
const BOTH = { ...N, lyingDown: true, phoneUsage: true, headDown: true };
const ABSENT = { presence: false, lyingDown: false, phoneUsage: false, headDown: false, handVisible: false };
const AMBIG = { ...N, headDown: true, handVisible: false };

/** 학생별 시나리오: 프레임 번호 → 카테고리(null 이면 카메라 분석 불가, undefined 면 전송 안 함) */
const scenarios = {
  101: () => N, //                                       계속 정상
  102: (i) => (i >= 6 ? PHONE : WRITING), //             2분 뒤부터 휴대폰 → 의심(1분) → 비몰입(3분)
  103: (i) => (i >= 4 && i < 30 ? LYING : N), //         엎드림 후 정상 복귀(2장) → 해제
  104: (i) => (i >= 8 && i < 11 ? ABSENT : N), //        짧은 이석(60초) → 변화 없음
  105: (i) => (i >= 5 ? (i % 4 === 0 ? N : BOTH) : N), //휴대폰+엎드림, 정상 1장씩 끼어듦 → 유지
  106: () => AMBIG, //                                   고개 숙임·손 미검출만 → 비몰입 아님
  107: (i) => (i >= 10 && i < 14 ? null : i >= 14 ? ABSENT : N), // 카메라 불가 → 확인 필요, 이후 이탈
  108: (i) => (i < 12 ? N : undefined), //               4분 뒤 전송 중단 → 수신 끊김 확인 필요
};

const sessionSuffix = Date.now().toString(36);
const start = Date.now() - FRAMES * INTERVAL_S * 1000;

async function post(body) {
  const res = await fetch(`${API}/api/vision/results`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify(body),
  });
  return res.ok ? (await res.json()).result : `HTTP ${res.status}`;
}

for (let i = 0; i < FRAMES; i++) {
  const capturedAt = new Date(start + i * INTERVAL_S * 1000).toISOString();
  const line = [];
  for (const [studentId, scenario] of Object.entries(scenarios)) {
    const c = scenario(i);
    if (c === undefined) continue;
    const frameId = `sim-${sessionSuffix}-${studentId}-${i}`;
    const body = {
      studentId: Number(studentId),
      sessionId: `sim-${sessionSuffix}-${studentId}`,
      frameId,
      capturedAt,
      imageRef: frameId,
      ...(c === null ? { frameStatus: "UNAVAILABLE" } : { categories: c }),
    };
    try {
      line.push(`${studentId}:${await post(body)}`);
    } catch (e) {
      line.push(`${studentId}:ERR ${e.message}`);
    }
  }
  console.log(`#${String(i).padStart(3, "0")} ${capturedAt} ${line.join(" ")}`);
  await new Promise((r) => setTimeout(r, (INTERVAL_S / SPEED) * 1000));
}
console.log("완료. 108번은 전송을 멈췄으므로 약 60초 뒤 '확인 필요'로 바뀝니다.");
