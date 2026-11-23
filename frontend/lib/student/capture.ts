import type { CategoryInput, VisionCategoryReadings, VisionFrameMetadata, VisionIngestResponse } from "@runners-high/contracts";

// 학생 기기 캡처·전송 로직(순수). 브라우저 API(카메라·캔버스)는 화면 컴포넌트가 맡는다.

export function newSessionId(studentId: number, nowMs: number): string {
  return `web-${studentId}-${nowMs.toString(36)}`;
}

/** 세션 안에서 순서가 드러나는 고유 frameId. 재전송해도 같은 값이라 서버가 중복을 걸러 낸다. */
export function frameIdOf(sessionId: string, seq: number): string {
  return `${sessionId}-${String(seq).padStart(6, "0")}`;
}

/** 로컬 시각대 오프셋을 포함한 ISO-8601 (예: 2026-11-06T14:30:00.000+09:00) */
export function isoWithOffset(date: Date): string {
  const pad = (n: number, w = 2) => String(Math.abs(n)).padStart(w, "0");
  const offsetMin = -date.getTimezoneOffset();
  const sign = offsetMin >= 0 ? "+" : "-";
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}.${pad(date.getMilliseconds(), 3)}${sign}${pad(Math.floor(Math.abs(offsetMin) / 60))}:${pad(Math.abs(offsetMin) % 60)}`;
}

/** 카테고리 값 하나를 true / false / "unknown" 으로 (값만 보낸 형식과 { value, confidence } 형식 모두) */
export function categoryValue(input: CategoryInput): boolean | "unknown" {
  return typeof input === "object" && input !== null ? input.value : input;
}

/**
 * SPEC-014 v4: 평소(정상) 프레임은 결과만 보내고, 이미지는 행동이 감지되었거나 판단할 수 없는 프레임에만 붙인다.
 * 서버 판정 규칙과 같은 기준이다 — 자리 비움(presence≠true), 엎드림·휴대폰(≠false), 손 미검출(handVisible≠true).
 * headDown 은 판정에 쓰이지 않으므로 보지 않는다. 이 기준이면 근거 이미지(최초 감지·중간·확정)는 모두 이미지가 있는 프레임이다.
 */
export function shouldAttachImage(categories: VisionCategoryReadings): boolean {
  return categoryValue(categories.presence) !== true
    || categoryValue(categories.lyingDown) !== false
    || categoryValue(categories.phoneUsage) !== false
    || categoryValue(categories.handVisible) !== true;
}

export function buildMetadata(input: {
  studentId: number;
  sessionId: string;
  frameId: string;
  capturedAt: Date;
  categories: VisionCategoryReadings | null;
}): VisionFrameMetadata {
  const base = {
    studentId: input.studentId,
    sessionId: input.sessionId,
    frameId: input.frameId,
    capturedAt: isoWithOffset(input.capturedAt),
  };
  return input.categories ? { ...base, frameStatus: "OK", categories: input.categories } : { ...base, frameStatus: "UNAVAILABLE" };
}

export interface QueuedFrame {
  readonly metadata: VisionFrameMetadata;
  readonly image: Blob | null;
  attempts: number;
}

export type SendFn = (frame: QueuedFrame) => Promise<VisionIngestResponse>;

/** 오류에 retryable=false 가 있으면 다시 보내지 않는다(없으면 네트워크 오류로 보고 재시도) */
function isRetryable(e: unknown): boolean {
  if (typeof e === "object" && e !== null && "retryable" in e) return (e as { retryable: unknown }).retryable !== false;
  return true;
}

export type QueueEvent =
  | { kind: "sent"; frame: QueuedFrame; response: VisionIngestResponse }
  | { kind: "retry"; frame: QueuedFrame; error: string }
  | { kind: "dropped"; frame: QueuedFrame; error: string };

/**
 * 전송 대기열: 캡처 순서대로 한 장씩 보낸다(비동기 전송, 화면을 막지 않음).
 *
 * - `head`  : 지금 전송 중이거나, 재시도할 오류로 다음 전송을 기다리는 프레임(최대 1장).
 * - `waiting`: 아직 보내지 않은 프레임. 용량(maxItems)과 overflow 정책(가장 오래된 것부터 버림)은 여기에만 적용한다.
 *
 * head 는 waiting 과 분리되어 있어 전송 중에 새 프레임이 들어와 overflow 가 나도 밀려나지 않는다.
 * 전송이 끝나면 위치(shift)가 아니라 head 로 잡아 둔 바로 그 프레임만 정리하므로 다른 프레임을 지우지 않는다.
 * 네트워크·서버 오류는 head 에 남겨 다음 flush 에 같은 frameId 로 다시 보낸다(서버가 중복을 거름).
 * 요청 자체가 잘못된 경우(4xx)나 재시도 한도를 넘으면 버린다.
 * flush 는 한 번에 하나만 실행되며, 실행 중에 다시 부르면 진행 중인 같은 작업을 돌려준다(동시 send 없음).
 */
export class UploadQueue {
  private readonly waiting: QueuedFrame[] = [];
  private head: QueuedFrame | null = null;
  private current: Promise<void> | null = null;

  constructor(
    private readonly send: SendFn,
    private readonly onEvent: (e: QueueEvent) => void = () => {},
    private readonly maxItems = 30,
    private readonly maxAttempts = 5,
  ) {}

  /** 보내지 못한 프레임 수(전송 중·재시도 대기 1장 포함) */
  get size(): number {
    return this.waiting.length + (this.head ? 1 : 0);
  }

  enqueue(frame: Omit<QueuedFrame, "attempts">): void {
    this.waiting.push({ ...frame, attempts: 0 });
    while (this.waiting.length > this.maxItems) {
      const dropped = this.waiting.shift();
      if (dropped) this.onEvent({ kind: "dropped", frame: dropped, error: "대기열이 가득 차 오래된 프레임을 버렸습니다." });
    }
  }

  /** 대기 중인 프레임을 순서대로 보낸다. 재시도할 오류가 나면 그 자리에서 멈춘다(순서 유지). */
  flush(): Promise<void> {
    if (!this.current) {
      this.current = this.drain().finally(() => {
        this.current = null;
      });
    }
    return this.current;
  }

  private async drain(): Promise<void> {
    for (;;) {
      if (!this.head) {
        const next = this.waiting.shift();
        if (!next) return;
        this.head = next;
      }
      const frame = this.head;
      frame.attempts += 1;
      try {
        const response = await this.send(frame);
        this.head = null;
        this.onEvent({ kind: "sent", frame, response });
      } catch (e) {
        const message = e instanceof Error ? e.message : String(e);
        if (!isRetryable(e) || frame.attempts >= this.maxAttempts) {
          this.head = null;
          this.onEvent({ kind: "dropped", frame, error: message });
          continue;
        }
        this.onEvent({ kind: "retry", frame, error: message });
        return; // head 에 남겨 두고 다음 flush 에서 같은 프레임부터 다시 보낸다
      }
    }
  }
}
