"use client";

import type { FrameOutcome, VisionCategories, VisionMe } from "@runners-high/contracts";
import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { createManualAnalyzer, DEFAULT_CATEGORIES, type FrameAnalyzer } from "../../lib/student/analyzer";
import { createStudentApi, StudentApiError, type StudentApi } from "../../lib/student/api";
import { buildMetadata, frameIdOf, newSessionId, shouldAttachImage, UploadQueue, type QueueEvent } from "../../lib/student/capture";
import { supervisorApiBaseUrl } from "../../lib/supervisor/api";
import { formatKstTime } from "../../lib/supervisor/format";
import sv from "../supervisor/supervisor.module.css";
import styles from "./student.module.css";

// 학생 기기용 개발 화면: 카메라 연결 → 주기적 캡처 → 분석기(현재 수동 입력) → 이미지+결과 비동기 전송 → 처리 결과 확인.
// 실제 학생 웹사이트에 붙일 때는 이 화면의 캡처·전송 흐름(lib/student)을 그대로 쓰고 분석기만 실제 모델로 바꾼다.

const TOKEN_KEY = "runners-high.student.token";
const MAX_WIDTH = 640;
const JPEG_QUALITY = 0.7;

type Phase = "idle" | "running" | "paused" | "ended";
type CameraState = { kind: "off" } | { kind: "starting" } | { kind: "on" } | { kind: "error"; message: string };

interface LogItem {
  readonly frameId: string;
  readonly capturedAt: string;
  readonly sizeKb: number | null;
  readonly unavailable: boolean;
  send: "queued" | "sent" | "duplicate" | "retry" | "dropped";
  imageStored?: boolean;
  outcome?: FrameOutcome;
  error?: string;
}

const CATEGORY_FIELDS: { key: keyof VisionCategories; label: string }[] = [
  { key: "presence", label: "자리에 있음" },
  { key: "lyingDown", label: "엎드림" },
  { key: "phoneUsage", label: "휴대폰 사용" },
  { key: "headDown", label: "고개 숙임" },
  { key: "handVisible", label: "손 보임" },
];

const OUTCOME_LABEL: Record<FrameOutcome, string> = {
  PENDING: "판정 대기",
  APPLIED: "판정 반영",
  IGNORED_OUT_OF_ORDER: "순서 늦음(미반영)",
  IGNORED_SESSION_PAUSED: "휴식 중(미반영)",
  IGNORED_SESSION_ENDED: "종료 세션(미반영)",
  REJECTED_SESSION_MISMATCH: "세션 불일치",
  FAILED_INVALID_DATA: "데이터 형식 오류(미반영)",
  FAILED_RETRY_EXHAUSTED: "서버 일시 오류(미반영)",
  FAILED: "처리 오류(미반영)",
};

function readToken(): string | null {
  try {
    return window.sessionStorage.getItem(TOKEN_KEY);
  } catch {
    return null;
  }
}

function writeToken(token: string | null) {
  try {
    if (token) window.sessionStorage.setItem(TOKEN_KEY, token);
    else window.sessionStorage.removeItem(TOKEN_KEY);
  } catch {
    // 저장 불가: 메모리로만 유지
  }
}

export default function StudentCapture() {
  const [token, setToken] = useState<string | null>(null);
  const [me, setMe] = useState<VisionMe | null>(null);
  const [loginError, setLoginError] = useState<string | null>(null);
  const [ready, setReady] = useState(false);
  const baseUrl = supervisorApiBaseUrl();
  const api = useMemo(() => (token ? createStudentApi(baseUrl, token) : null), [baseUrl, token]);

  useEffect(() => {
    setToken(readToken());
    setReady(true);
  }, []);

  useEffect(() => {
    if (!api) return;
    let cancelled = false;
    api.me()
      .then((m) => {
        if (cancelled) return;
        if (m.principalType !== "STUDENT" || m.studentId === null) {
          setLoginError("학생 기기 토큰이 아닙니다.");
          writeToken(null);
          setToken(null);
          return;
        }
        setMe(m);
      })
      .catch((e: unknown) => {
        if (cancelled) return;
        setLoginError(e instanceof StudentApiError && (e.status === 401 || e.status === 403)
          ? "토큰이 올바르지 않습니다."
          : "감독관 API 서버에 연결하지 못했습니다. 서버 실행 여부를 확인하세요.");
        writeToken(null);
        setToken(null);
      });
    return () => { cancelled = true; };
  }, [api]);

  const logout = useCallback(() => {
    writeToken(null);
    setToken(null);
    setMe(null);
  }, []);

  function login(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const value = String(new FormData(e.currentTarget).get("token") ?? "").trim();
    if (!value) return;
    setLoginError(null);
    writeToken(value);
    setToken(value);
  }

  if (!ready) return <div className={sv.root}><p className={sv.placeholder}>불러오는 중…</p></div>;

  return (
    <div className={sv.root}>
      <header className={sv.header}>
        <div className={sv.title}>
          <span className={sv.logo} aria-hidden="true">◉</span>
          <h1>학습 카메라</h1>
          <span className={sv.tag}>개발용 · 학생 기기</span>
        </div>
        {me && (
          <div className={sv.statusBarGroup}>
            <span>{me.studentName}{me.seatLabel ? ` (${me.seatLabel})` : ""}</span>
            <button type="button" className={`${sv.btn} ${sv.btnSm}`} onClick={logout}>나가기</button>
          </div>
        )}
      </header>
      <main className={sv.main}>
        {!api || !me ? (
          <section className={`${sv.panel} ${sv.login}`} aria-labelledby="student-login">
            <h2 id="student-login">학생 기기 연결</h2>
            <p className={sv.muted}>카메라 이미지는 소속 기관 감독관만 볼 수 있습니다.</p>
            <form onSubmit={login}>
              <label htmlFor="token">학생 기기 토큰</label>
              <input id="token" name="token" type="password" autoComplete="off" required />
              <button type="submit" className={`${sv.btn} ${sv.btnPrimary}`}>연결</button>
            </form>
            {loginError && <p className={`${sv.placeholder} ${sv.placeholderError}`} role="alert">{loginError}</p>}
            <p className={sv.notice}>개발 환경 토큰: dev-student-101 ~ dev-student-108 (supervisor-api/README.md)</p>
          </section>
        ) : (
          <CaptureConsole api={api} me={me} />
        )}
      </main>
    </div>
  );
}

function CaptureConsole({ api, me }: { api: StudentApi; me: VisionMe }) {
  const studentId = me.studentId as number;
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const sessionRef = useRef<string | null>(null);
  const seqRef = useRef(0);
  const timerRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const categoriesRef = useRef<VisionCategories>(DEFAULT_CATEGORIES);

  const [phase, setPhase] = useState<Phase>("idle");
  const [camera, setCamera] = useState<CameraState>({ kind: "off" });
  const [intervalSec, setIntervalSec] = useState(20);
  const [categories, setCategories] = useState<VisionCategories>(DEFAULT_CATEGORIES);
  const [log, setLog] = useState<LogItem[]>([]);
  const [pending, setPending] = useState(0);
  const [message, setMessage] = useState<string | null>(null);

  categoriesRef.current = categories;
  const analyzer: FrameAnalyzer = useMemo(() => createManualAnalyzer(() => categoriesRef.current), []);

  const updateLog = useCallback((frameId: string, patch: Partial<LogItem>) => {
    setLog((items) => items.map((it) => (it.frameId === frameId ? { ...it, ...patch } : it)));
  }, []);

  const queue = useMemo(() => {
    const onEvent = (e: QueueEvent) => {
      const id = e.frame.metadata.frameId;
      if (e.kind === "sent") {
        updateLog(id, { send: e.response.result === "DUPLICATE" ? "duplicate" : "sent", imageStored: e.response.imageStored, error: undefined });
        // 비동기 판정 결과 확인(송수신 확인용)
        setTimeout(() => {
          api.frameStatus(id).then((s) => updateLog(id, { outcome: s.outcome })).catch(() => {});
        }, 1500);
      } else if (e.kind === "retry") {
        updateLog(id, { send: "retry", error: e.error });
      } else {
        updateLog(id, { send: "dropped", error: e.error });
      }
    };
    return new UploadQueue((f) => api.sendFrame(f.metadata, f.image), onEvent);
  }, [api, updateLog]);

  const flush = useCallback(async () => {
    await queue.flush();
    setPending(queue.size);
  }, [queue]);

  // 오류로 남은 프레임은 5초마다 다시 보낸다
  useEffect(() => {
    const t = setInterval(() => { if (queue.size > 0) void flush(); }, 5000);
    return () => clearInterval(t);
  }, [queue, flush]);

  const stopCamera = useCallback(() => {
    streamRef.current?.getTracks().forEach((t) => t.stop());
    streamRef.current = null;
    if (videoRef.current) videoRef.current.srcObject = null;
    setCamera({ kind: "off" });
  }, []);

  const startCamera = useCallback(async () => {
    if (!navigator.mediaDevices?.getUserMedia) {
      setCamera({ kind: "error", message: "이 브라우저는 카메라를 지원하지 않습니다(https 또는 localhost 필요)." });
      return false;
    }
    setCamera({ kind: "starting" });
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ video: { width: { ideal: 640 }, height: { ideal: 480 } }, audio: false });
      streamRef.current = stream;
      stream.getVideoTracks().forEach((track) => {
        track.onended = () => setCamera({ kind: "error", message: "카메라 연결이 끊겼습니다. 분석 불가 프레임으로 보냅니다." });
      });
      if (videoRef.current) {
        videoRef.current.srcObject = stream;
        await videoRef.current.play().catch(() => {});
      }
      setCamera({ kind: "on" });
      return true;
    } catch (e) {
      const name = e instanceof DOMException ? e.name : "";
      setCamera({
        kind: "error",
        message: name === "NotAllowedError" ? "카메라 권한이 거부되었습니다. 브라우저 설정에서 허용하세요."
          : name === "NotFoundError" ? "연결된 카메라가 없습니다." : "카메라를 켜지 못했습니다.",
      });
      return false;
    }
  }, []);

  /** 현재 화면을 JPEG 로 캡처한다. 카메라가 없거나 영상이 준비되지 않으면 null */
  const grab = useCallback(async (): Promise<Blob | null> => {
    const video = videoRef.current;
    const canvas = canvasRef.current;
    const live = streamRef.current?.getVideoTracks().some((t) => t.readyState === "live");
    if (!video || !canvas || !live || video.videoWidth === 0) return null;
    const scale = Math.min(1, MAX_WIDTH / video.videoWidth);
    canvas.width = Math.round(video.videoWidth * scale);
    canvas.height = Math.round(video.videoHeight * scale);
    const ctx = canvas.getContext("2d");
    if (!ctx) return null;
    ctx.drawImage(video, 0, 0, canvas.width, canvas.height);
    return new Promise((resolve) => canvas.toBlob((b) => resolve(b), "image/jpeg", JPEG_QUALITY));
  }, []);

  const captureOnce = useCallback(async () => {
    const sessionId = sessionRef.current;
    if (!sessionId) return;
    seqRef.current += 1;
    const frameId = frameIdOf(sessionId, seqRef.current);
    const capturedAt = new Date();
    const image = await grab();
    const result = image ? await analyzer.analyze(image).catch(() => null) : null;
    const metadata = buildMetadata({ studentId, sessionId, frameId, capturedAt, categories: result });
    // SPEC-003 v4: 행동 감지·판단 불가 프레임만 이미지를 붙인다. 평소 프레임과 분석 불가 프레임은 결과만 보낸다.
    const sendImage = result && shouldAttachImage(result) ? image : null;
    setLog((items) => [{
      frameId,
      capturedAt: capturedAt.toISOString(),
      sizeKb: sendImage ? Math.round(sendImage.size / 102.4) / 10 : null,
      unavailable: !result,
      send: "queued" as const,
    }, ...items].slice(0, 12));
    queue.enqueue({ metadata, image: sendImage });
    setPending(queue.size);
    void flush();
  }, [analyzer, flush, grab, queue, studentId]);

  const startTimer = useCallback(() => {
    if (timerRef.current) clearInterval(timerRef.current);
    timerRef.current = setInterval(() => void captureOnce(), intervalSec * 1000);
  }, [captureOnce, intervalSec]);

  const stopTimer = useCallback(() => {
    if (timerRef.current) clearInterval(timerRef.current);
    timerRef.current = null;
  }, []);

  // 캡처 간격을 바꾸면 진행 중인 타이머에 반영
  useEffect(() => {
    if (phase === "running") startTimer();
  }, [phase, startTimer]);

  useEffect(() => () => {
    stopTimer();
    streamRef.current?.getTracks().forEach((t) => t.stop());
  }, [stopTimer]);

  async function start() {
    setMessage(null);
    await startCamera();
    sessionRef.current = newSessionId(studentId, Date.now());
    seqRef.current = 0;
    setLog([]);
    setPhase("running");
    void captureOnce();
  }

  async function changeSession(state: "PAUSED" | "ACTIVE" | "ENDED") {
    const sessionId = sessionRef.current;
    if (!sessionId) return;
    setMessage(null);
    if (state !== "ACTIVE") stopTimer();
    await flush();
    try {
      const result = await api.updateSession(sessionId, state);
      // 202: 서버가 대기 시간을 넘겼지만 처리 중이라 곧 반영된다(같은 요청을 다시 보내지 않음)
      if (result.change === "IN_PROGRESS") setMessage("세션 변경을 처리 중입니다. 곧 반영됩니다.");
    } catch (e) {
      // 첫 프레임이 서버에 도착하기 전이면 세션이 아직 없다(404)
      setMessage(e instanceof Error ? `세션 변경 실패: ${e.message}` : "세션 변경 실패");
      if (state === "ACTIVE") return;
    }
    if (state === "PAUSED") setPhase("paused");
    if (state === "ACTIVE") {
      setPhase("running");
      void captureOnce();
    }
    if (state === "ENDED") {
      setPhase("ended");
      stopCamera();
      sessionRef.current = null;
    }
  }

  return (
    <div className={styles.layout}>
      <section className={sv.panel} aria-labelledby="camera-title">
        <div className={sv.panelHead}>
          <h2 id="camera-title">카메라</h2>
          <p className={sv.muted}>
            {phase === "running" ? `${intervalSec}초마다 캡처해 보냅니다.` : phase === "paused" ? "휴식 중: 캡처하지 않습니다." : "학습을 시작하면 카메라가 켜집니다."}
          </p>
        </div>
        <div className={styles.videoWrap}>
          <video ref={videoRef} className={styles.video} muted playsInline aria-label="카메라 미리보기" />
          {camera.kind !== "on" && (
            <div className={styles.overlay} role="status">
              {camera.kind === "off" ? "카메라 꺼짐" : camera.kind === "starting" ? "카메라 연결 중…" : camera.message}
            </div>
          )}
        </div>
        <canvas ref={canvasRef} hidden />
        <div className={styles.controls}>
          {(phase === "idle" || phase === "ended") && (
            <button type="button" className={`${sv.btn} ${sv.btnPrimary}`} onClick={() => void start()}>학습 시작</button>
          )}
          {phase === "running" && (
            <>
              <button type="button" className={sv.btn} onClick={() => void captureOnce()}>지금 캡처</button>
              <button type="button" className={sv.btn} onClick={() => void changeSession("PAUSED")}>휴식</button>
              <button type="button" className={sv.btn} onClick={() => void changeSession("ENDED")}>학습 종료</button>
            </>
          )}
          {phase === "paused" && (
            <>
              <button type="button" className={`${sv.btn} ${sv.btnPrimary}`} onClick={() => void changeSession("ACTIVE")}>다시 시작</button>
              <button type="button" className={sv.btn} onClick={() => void changeSession("ENDED")}>학습 종료</button>
            </>
          )}
          {camera.kind === "error" && phase === "running" && (
            <button type="button" className={sv.btn} onClick={() => void startCamera()}>카메라 다시 연결</button>
          )}
          <label>
            캡처 간격{" "}
            <select className={styles.select} value={intervalSec} onChange={(e) => setIntervalSec(Number(e.target.value))}>
              <option value={5}>5초(테스트)</option>
              <option value={10}>10초(테스트)</option>
              <option value={20}>20초</option>
            </select>
          </label>
        </div>
        {message && <p className={sv.errorText} role="alert">{message}</p>}
        <p className={sv.notice}>
          캡처 이미지는 서버에 저장되며 소속 기관 감독관만 확인할 수 있습니다. 브라우저 탭을 숨기면 캡처가 늦어지거나 멈출 수 있습니다.
        </p>
      </section>

      <div className={sv.board}>
        <section className={sv.panel} aria-labelledby="analyzer-title">
          <div className={sv.panelHead}>
            <h2 id="analyzer-title">분석 결과</h2>
            <p className={sv.muted}>{analyzer.label}</p>
          </div>
          <fieldset className={styles.categories}>
            <legend className={sv.srOnly}>5개 카테고리</legend>
            {CATEGORY_FIELDS.map((f) => (
              <label key={f.key}>
                <input
                  type="checkbox"
                  checked={categories[f.key]}
                  onChange={(e) => setCategories((c) => ({ ...c, [f.key]: e.target.checked }))}
                />
                {f.label}
              </label>
            ))}
          </fieldset>
          <p className={sv.notice}>실제 Vision AI 모델이 정해지면 이 수동 입력 대신 모델 결과가 들어갑니다.</p>
        </section>

        <section className={sv.panel} aria-labelledby="sent-title">
          <div className={sv.panelHead}>
            <h2 id="sent-title">전송 기록</h2>
            <p className={sv.muted}>대기 {pending}건</p>
          </div>
          {log.length === 0 ? (
            <p className={sv.muted}>아직 보낸 프레임이 없습니다.</p>
          ) : (
            <ul className={styles.log}>
              {log.map((item) => (
                <li key={item.frameId} className={styles.logItem}>
                  <span>{formatKstTime(item.capturedAt)}</span>
                  <span>{item.unavailable ? "분석 불가" : item.sizeKb !== null ? `이미지 ${item.sizeKb}KB` : "결과만(평소)"}</span>
                  <span className={item.send === "sent" || item.send === "duplicate" ? styles.ok : item.send === "dropped" ? styles.bad : styles.warn}>
                    {item.send === "queued" ? "전송 대기" : item.send === "sent" ? "수신됨" : item.send === "duplicate" ? "이미 수신됨" : item.send === "retry" ? "재시도 예정" : "전송 포기"}
                  </span>
                  {item.imageStored === false && item.sizeKb !== null && <span className={styles.warn}>이미지 미저장</span>}
                  {item.outcome && (
                    <span className={item.outcome === "APPLIED" ? styles.ok : styles.warn}>{OUTCOME_LABEL[item.outcome]}</span>
                  )}
                  {item.error && <span className={sv.muted}>{item.error}</span>}
                </li>
              ))}
            </ul>
          )}
        </section>
      </div>
    </div>
  );
}
