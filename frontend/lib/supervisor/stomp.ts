// 최소 STOMP 1.2 클라이언트(브라우저 WebSocket 위). 외부 의존성 없이 CONNECT·SUBSCRIBE·MESSAGE·heart-beat·재연결만 지원한다.
// 서버(Spring simple broker)는 구독 시 기관 권한을 다시 검사하며, 실패하면 ERROR 프레임 후 연결을 끊는다.

export interface StompFrame {
  readonly command: string;
  readonly headers: Readonly<Record<string, string>>;
  readonly body: string;
}

const NULL = "\u0000";

function escapeHeader(value: string): string {
  return value.replace(/\\/g, "\\\\").replace(/\r/g, "\\r").replace(/\n/g, "\\n").replace(/:/g, "\\c");
}

function unescapeHeader(value: string): string {
  return value.replace(/\\(.)/g, (_, c: string) => (c === "n" ? "\n" : c === "r" ? "\r" : c === "c" ? ":" : c));
}

export function encodeFrame(command: string, headers: Record<string, string> = {}, body = ""): string {
  const lines = [command];
  for (const [k, v] of Object.entries(headers)) lines.push(`${escapeHeader(k)}:${escapeHeader(v)}`);
  // CONNECT 프레임 헤더는 1.2 규격상 escape 하지 않지만, 토큰 값에 특수문자가 없으므로 동일하게 처리한다.
  return `${lines.join("\n")}\n\n${body}${NULL}`;
}

/** 수신 버퍼에서 완성된 프레임을 꺼낸다. heart-beat(EOL)는 건너뛴다. */
export function parseFrames(buffer: string): { frames: StompFrame[]; rest: string } {
  const frames: StompFrame[] = [];
  let rest = buffer;
  for (;;) {
    rest = rest.replace(/^(\r?\n)+/, "");
    const end = rest.indexOf(NULL);
    if (end < 0) break;
    const raw = rest.slice(0, end);
    rest = rest.slice(end + 1);
    const sep = raw.search(/\r?\n\r?\n/);
    const head = sep < 0 ? raw : raw.slice(0, sep);
    const body = sep < 0 ? "" : raw.slice(sep).replace(/^\r?\n\r?\n/, "");
    const [command = "", ...headerLines] = head.split(/\r?\n/);
    const headers: Record<string, string> = {};
    for (const line of headerLines) {
      const i = line.indexOf(":");
      if (i < 0) continue;
      const key = unescapeHeader(line.slice(0, i));
      // 같은 헤더가 반복되면 첫 값이 우선(STOMP 1.2)
      if (!(key in headers)) headers[key] = unescapeHeader(line.slice(i + 1));
    }
    frames.push({ command, headers, body });
  }
  return { frames, rest };
}

export type ConnectionState = "connecting" | "connected" | "reconnecting" | "closed";

export interface WebSocketLike {
  readyState: number;
  onopen: ((ev: unknown) => void) | null;
  onmessage: ((ev: { data: unknown }) => void) | null;
  onclose: ((ev: unknown) => void) | null;
  onerror: ((ev: unknown) => void) | null;
  send(data: string): void;
  close(): void;
}

export interface StompClientOptions {
  readonly url: string;
  readonly connectHeaders?: Record<string, string>;
  readonly createSocket?: (url: string) => WebSocketLike;
  readonly reconnectDelaysMs?: readonly number[];
  readonly heartbeatMs?: number;
  readonly onStateChange?: (state: ConnectionState) => void;
  /** CONNECTED 수신 시(최초·재연결 모두). 화면은 여기서 HTTP 재동기화를 한다. */
  readonly onConnected?: () => void;
  readonly onError?: (message: string) => void;
  readonly setTimer?: (fn: () => void, ms: number) => unknown;
  readonly clearTimer?: (handle: unknown) => void;
}

type Handler = (body: string, frame: StompFrame) => void;

export class StompClient {
  private socket: WebSocketLike | null = null;
  private buffer = "";
  private readonly subs = new Map<string, { destination: string; handler: Handler }>();
  private nextSubId = 0;
  private attempt = 0;
  private stopped = true;
  private connected = false;
  private reconnectTimer: unknown = null;
  private heartbeatTimer: unknown = null;
  private readonly opts: StompClientOptions;

  constructor(opts: StompClientOptions) {
    this.opts = opts;
  }

  activate(): void {
    if (!this.stopped) return;
    this.stopped = false;
    this.open("connecting");
  }

  deactivate(): void {
    this.stopped = true;
    this.clear(this.reconnectTimer);
    this.clear(this.heartbeatTimer);
    if (this.socket && this.connected) {
      try {
        this.socket.send(encodeFrame("DISCONNECT"));
      } catch {
        // 이미 닫힘
      }
    }
    this.socket?.close();
    this.socket = null;
    this.connected = false;
    this.opts.onStateChange?.("closed");
  }

  /** 구독은 재연결 시 자동으로 다시 등록된다. 반환 함수로 해지한다. */
  subscribe(destination: string, handler: Handler): () => void {
    const id = `sub-${this.nextSubId++}`;
    this.subs.set(id, { destination, handler });
    if (this.connected) this.sendSubscribe(id, destination);
    return () => {
      this.subs.delete(id);
      if (this.connected) this.socket?.send(encodeFrame("UNSUBSCRIBE", { id }));
    };
  }

  private open(state: ConnectionState): void {
    this.opts.onStateChange?.(state);
    const create = this.opts.createSocket ?? ((url: string) => new WebSocket(url) as unknown as WebSocketLike);
    const socket = create(this.opts.url);
    this.socket = socket;
    this.buffer = "";
    socket.onopen = () => {
      const hb = this.opts.heartbeatMs ?? 10_000;
      socket.send(encodeFrame("CONNECT", {
        "accept-version": "1.2",
        host: "/",
        "heart-beat": `${hb},${hb}`,
        ...(this.opts.connectHeaders ?? {}),
      }));
    };
    socket.onmessage = (ev) => this.receive(typeof ev.data === "string" ? ev.data : "");
    socket.onerror = () => {
      // close 이벤트에서 재연결한다.
    };
    socket.onclose = () => {
      if (this.socket !== socket) return;
      this.connected = false;
      this.clear(this.heartbeatTimer);
      if (this.stopped) return;
      this.scheduleReconnect();
    };
  }

  private receive(data: string): void {
    const { frames, rest } = parseFrames(this.buffer + data);
    this.buffer = rest;
    for (const frame of frames) {
      if (frame.command === "CONNECTED") {
        this.connected = true;
        this.attempt = 0;
        for (const [id, sub] of this.subs) this.sendSubscribe(id, sub.destination);
        this.startHeartbeat();
        this.opts.onStateChange?.("connected");
        this.opts.onConnected?.();
      } else if (frame.command === "MESSAGE") {
        const sub = this.subs.get(frame.headers.subscription ?? "");
        sub?.handler(frame.body, frame);
      } else if (frame.command === "ERROR") {
        this.opts.onError?.(frame.headers.message ?? (frame.body || "STOMP ERROR"));
      }
    }
  }

  private sendSubscribe(id: string, destination: string): void {
    this.socket?.send(encodeFrame("SUBSCRIBE", { id, destination, ack: "auto" }));
  }

  private startHeartbeat(): void {
    this.clear(this.heartbeatTimer);
    const ms = this.opts.heartbeatMs ?? 10_000;
    if (ms <= 0) return;
    const beat = () => {
      if (!this.connected) return;
      try {
        this.socket?.send("\n");
      } catch {
        // 다음 close 에서 처리
      }
      this.heartbeatTimer = this.timer(beat, ms);
    };
    this.heartbeatTimer = this.timer(beat, ms);
  }

  private scheduleReconnect(): void {
    const delays = this.opts.reconnectDelaysMs ?? [1000, 2000, 5000, 10_000, 30_000];
    const delay = delays[Math.min(this.attempt, delays.length - 1)] ?? 30_000;
    this.attempt += 1;
    this.opts.onStateChange?.("reconnecting");
    this.reconnectTimer = this.timer(() => {
      if (!this.stopped) this.open("reconnecting");
    }, delay);
  }

  private timer(fn: () => void, ms: number): unknown {
    return (this.opts.setTimer ?? ((f, t) => setTimeout(f, t)))(fn, ms);
  }

  private clear(handle: unknown): void {
    if (handle === null) return;
    (this.opts.clearTimer ?? ((h) => clearTimeout(h as ReturnType<typeof setTimeout>)))(handle);
  }
}
