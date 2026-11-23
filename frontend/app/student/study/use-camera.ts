"use client";

import type { VisionCategories } from "@runners-high/contracts";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { createManualAnalyzer, DEFAULT_CATEGORIES } from "../../../lib/student/analyzer";
import { createStudentApi, type StudentApi } from "../../../lib/student/api";
import { buildMetadata, frameIdOf, shouldAttachImage, UploadQueue } from "../../../lib/student/capture";
import { supervisorApiBaseUrl } from "../../../lib/supervisor/api";

// 학습 화면의 카메라 캡처(SPEC-017). 캡처·전송은 기존 학생 기기 흐름(lib/student, SPEC-015)을 그대로 쓴다.
// 실제 Vision 모델이 연결되기 전까지 분석기는 수동 입력(테스트용)이다.

const MAX_WIDTH = 640;
const JPEG_QUALITY = 0.7;

export type CameraState = { kind: "off" } | { kind: "starting" } | { kind: "on" } | { kind: "error"; message: string };

export interface CameraControl {
  readonly videoRef: React.RefObject<HTMLVideoElement | null>;
  readonly canvasRef: React.RefObject<HTMLCanvasElement | null>;
  readonly camera: CameraState;
  readonly running: boolean;
  readonly sent: number;
  readonly pending: number;
  readonly lastError: string | null;
  readonly categories: VisionCategories;
  setCategories(next: VisionCategories): void;
  /** 카메라를 켜고 monitoringSessionId 로 intervalSec 마다 보낸다 */
  start(monitoringSessionId: string, intervalSec: number): Promise<void>;
  /** 캡처만 멈춘다(카메라는 켜 둠) */
  pause(): void;
  resume(intervalSec: number): void;
  stop(): Promise<void>;
  vision: StudentApi;
}

export function useCamera(token: string, studentId: number): CameraControl {
  const vision = useMemo(() => createStudentApi(supervisorApiBaseUrl(), token), [token]);
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const timerRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const sessionRef = useRef<string | null>(null);
  const seqRef = useRef(0);
  const [camera, setCamera] = useState<CameraState>({ kind: "off" });
  const [running, setRunning] = useState(false);
  const [sent, setSent] = useState(0);
  const [pending, setPending] = useState(0);
  const [lastError, setLastError] = useState<string | null>(null);
  const [categories, setCategoriesState] = useState<VisionCategories>(DEFAULT_CATEGORIES);
  const categoriesRef = useRef<VisionCategories>(DEFAULT_CATEGORIES);
  const analyzer = useMemo(() => createManualAnalyzer(() => categoriesRef.current), []);

  const queue = useMemo(() => new UploadQueue((f) => vision.sendFrame(f.metadata, f.image), (e) => {
    if (e.kind === "sent") {
      setSent((n) => n + 1);
      setLastError(null);
    } else {
      setLastError(e.error);
    }
  }), [vision]);

  const flush = useCallback(async () => {
    await queue.flush();
    setPending(queue.size);
  }, [queue]);

  useEffect(() => {
    const t = setInterval(() => { if (queue.size > 0) void flush(); }, 5000);
    return () => clearInterval(t);
  }, [queue, flush]);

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
    queue.enqueue({ metadata, image: result && shouldAttachImage(result) ? image : null });
    setPending(queue.size);
    void flush();
  }, [analyzer, flush, grab, queue, studentId]);

  const startTimer = useCallback((intervalSec: number) => {
    if (timerRef.current) clearInterval(timerRef.current);
    timerRef.current = setInterval(() => void captureOnce(), intervalSec * 1000);
    setRunning(true);
  }, [captureOnce]);

  const stopTimer = useCallback(() => {
    if (timerRef.current) clearInterval(timerRef.current);
    timerRef.current = null;
    setRunning(false);
  }, []);

  const startCamera = useCallback(async () => {
    if (streamRef.current) return true;
    if (!navigator.mediaDevices?.getUserMedia) {
      setCamera({ kind: "error", message: "이 브라우저는 카메라를 지원하지 않아요(https 또는 localhost 필요). 분석 불가로 기록돼요." });
      return false;
    }
    setCamera({ kind: "starting" });
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ video: { width: { ideal: 640 }, height: { ideal: 480 } }, audio: false });
      streamRef.current = stream;
      if (videoRef.current) {
        videoRef.current.srcObject = stream;
        await videoRef.current.play().catch(() => undefined);
      }
      setCamera({ kind: "on" });
      return true;
    } catch (e) {
      const name = e instanceof DOMException ? e.name : "";
      setCamera({ kind: "error", message: name === "NotAllowedError" ? "카메라 권한이 거부되었어요." : name === "NotFoundError" ? "연결된 카메라가 없어요." : "카메라를 켜지 못했어요." });
      return false;
    }
  }, []);

  const stopCamera = useCallback(() => {
    streamRef.current?.getTracks().forEach((t) => t.stop());
    streamRef.current = null;
    if (videoRef.current) videoRef.current.srcObject = null;
    setCamera({ kind: "off" });
  }, []);

  useEffect(() => () => {
    if (timerRef.current) clearInterval(timerRef.current);
    streamRef.current?.getTracks().forEach((t) => t.stop());
  }, []);

  return {
    videoRef, canvasRef, camera, running, sent, pending, lastError, categories, vision,
    setCategories(next) { categoriesRef.current = next; setCategoriesState(next); },
    async start(monitoringSessionId, intervalSec) {
      // 새로고침 뒤 같은 카메라 세션을 이어 쓸 때 frameId 가 겹치지 않도록 시각 기반 순번에서 시작
      if (sessionRef.current !== monitoringSessionId) seqRef.current = Math.floor(Date.now() / 1000) % 1_000_000;
      sessionRef.current = monitoringSessionId;
      await startCamera();
      startTimer(intervalSec);
      void captureOnce();
    },
    pause() { stopTimer(); },
    resume(intervalSec) { startTimer(intervalSec); void captureOnce(); },
    async stop() {
      stopTimer();
      await flush();
      stopCamera();
      sessionRef.current = null;
    },
  };
}
