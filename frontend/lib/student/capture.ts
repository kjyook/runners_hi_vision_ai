import type { VisionCategories, VisionFrameMetadata, VisionIngestResponse } from "@runners-high/contracts";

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

export function buildMetadata(input: {
  studentId: number;
  sessionId: string;
  frameId: string;
  capturedAt: Date;
  categories: VisionCategories | null;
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
 * 네트워크·서버 오류는 남겨 두었다가 다음 기회에 같은 frameId 로 다시 보낸다.
 * 요청 자체가 잘못된 경우(4xx)는 버린다. 대기열이 넘치면 가장 오래된 것부터 버린다.
 */
export class UploadQueue {
  private readonly items: QueuedFrame[] = [];
  private running = false;

  constructor(
    private readonly send: SendFn,
    private readonly onEvent: (e: QueueEvent) => void = () => {},
    private readonly maxItems = 30,
    private readonly maxAttempts = 5,
  ) {}

  get size(): number {
    return this.items.length;
  }

  enqueue(frame: Omit<QueuedFrame, "attempts">): void {
    this.items.push({ ...frame, attempts: 0 });
    while (this.items.length > this.maxItems) {
      const dropped = this.items.shift();
      if (dropped) this.onEvent({ kind: "dropped", frame: dropped, error: "대기열이 가득 차 오래된 프레임을 버렸습니다." });
    }
  }

  /** 대기 중인 프레임을 순서대로 보낸다. 재시도할 오류가 나면 그 자리에서 멈춘다(순서 유지). */
  async flush(): Promise<void> {
    if (this.running) return;
    this.running = true;
    try {
      while (this.items.length > 0) {
        const frame = this.items[0]!;
        frame.attempts += 1;
        try {
          const response = await this.send(frame);
          this.items.shift();
          this.onEvent({ kind: "sent", frame, response });
        } catch (e) {
          const message = e instanceof Error ? e.message : String(e);
          const retryable = isRetryable(e);
          if (!retryable || frame.attempts >= this.maxAttempts) {
            this.items.shift();
            this.onEvent({ kind: "dropped", frame, error: message });
            continue;
          }
          this.onEvent({ kind: "retry", frame, error: message });
          return;
        }
      }
    } finally {
      this.running = false;
    }
  }
}
