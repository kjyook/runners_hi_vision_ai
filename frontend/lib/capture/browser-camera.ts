import type { EvidenceImageMimeType } from "@runners-high/contracts";
import type { CameraCapturePort, CameraFailure, CameraFrame, CaptureClock, CaptureTimeReader, CaptureTimeReading } from "./types";
import { isCaptureTimeReading } from "./capture-time.ts";

export class BrowserCameraError extends Error {
  readonly code: CameraFailure;
  constructor(code: CameraFailure) {
    super(code);
    this.name = "BrowserCameraError";
    this.code = code;
  }
}
export interface BrowserCameraState {
  readonly status: "idle" | "starting" | "ready" | "interrupted" | "error";
  readonly failure: CameraFailure | null;
}
export interface BrowserCamera extends CameraCapturePort {
  /** Must be called from the host's explicit camera setup flow; construction never asks permission. */
  start(signal?: AbortSignal): Promise<void>;
  getState(): BrowserCameraState;
  subscribe(listener: () => void): () => void;
}
export interface BrowserCameraOptions {
  readonly video: HTMLVideoElement;
  readonly mimeType: EvidenceImageMimeType;
  readonly jpegQuality: number;
  /** Resolution hints and maximum encoded dimensions; the aspect ratio is preserved. */
  readonly width: number;
  readonly height: number;
  readonly clock?: CaptureClock;
  readonly timeReader?: CaptureTimeReader;
  readonly mediaDevices?: Pick<MediaDevices, "getUserMedia">;
  readonly createCanvas?: () => HTMLCanvasElement;
}

function cameraError(error: unknown, fallback: CameraFailure): BrowserCameraError {
  if (error instanceof BrowserCameraError) return error;
  const name = error && typeof error === "object" && "name" in error ? error.name : null;
  const code: CameraFailure = name === "NotAllowedError" || name === "SecurityError" ? "permission_denied"
    : name === "NotFoundError" || name === "OverconstrainedError" ? "device_missing"
      : name === "NotReadableError" ? "device_busy"
        : name === "AbortError" ? "interrupted" : fallback;
  return new BrowserCameraError(code);
}
function stopTracks(stream: MediaStream): void {
  for (const track of stream.getTracks()) {
    try { track.stop(); } catch { /* Continue releasing the remaining tracks. */ }
  }
}
function abortable<T>(operation: Promise<T>, signal: AbortSignal): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    let finished = false;
    const complete = (action: () => void) => {
      if (finished) return;
      finished = true;
      signal.removeEventListener("abort", onAbort);
      action();
    };
    const onAbort = () => complete(() => reject(new BrowserCameraError("cancelled")));
    signal.addEventListener("abort", onAbort, { once: true });
    void operation.then((value) => complete(() => resolve(value)), (error: unknown) => complete(() => reject(error)));
    if (signal.aborted) onAbort();
  });
}

export function createBrowserCamera(options: BrowserCameraOptions): BrowserCamera {
  const { video, mimeType, jpegQuality, width, height } = options;
  if (!video || typeof video.play !== "function" || typeof video.pause !== "function"
    || !["image/jpeg", "image/png", "image/webp"].includes(mimeType)
    || typeof jpegQuality !== "number" || !Number.isFinite(jpegQuality) || jpegQuality < 0 || jpegQuality > 1
    || !Number.isSafeInteger(width) || !Number.isSafeInteger(height) || width < 1 || height < 1
    || width > 8192 || height > 8192
    || (options.timeReader !== undefined && (!options.timeReader || typeof options.timeReader.read !== "function"
      || typeof options.timeReader.monotonicNow !== "function"
      || typeof options.timeReader.frameTimingBudgetMs !== "number" || !Number.isFinite(options.timeReader.frameTimingBudgetMs)
      || options.timeReader.frameTimingBudgetMs < 0 || options.timeReader.frameTimingBudgetMs > Number.MAX_SAFE_INTEGER)))
    throw new BrowserCameraError("invalid_input");
  const clock = options.clock ?? { now: () => Date.now() };
  // This axis only identifies raw local samples; it is never a server synchronization claim.
  const fallbackGeneration = globalThis.crypto.randomUUID();
  const timeReader: CaptureTimeReader = options.timeReader ?? {
    frameTimingBudgetMs: 0,
    monotonicNow: () => globalThis.performance.now(),
    read: () => {
      const instant = clock.now();
      const monotonic = globalThis.performance.now();
      if (!Number.isFinite(instant) || Math.abs(instant) > 8.64e15) throw new BrowserCameraError("capture_failed");
      return Object.freeze({ capturedAt: new Date(instant).toISOString(), clockSyncId: null, clockUncertaintyMs: null,
        generation: fallbackGeneration, observedMonotonicMs: monotonic });
    },
  };
  const frameTimingBudgetMs = timeReader.frameTimingBudgetMs;
  const mediaDevices = options.mediaDevices ?? (typeof navigator === "undefined" ? undefined : navigator.mediaDevices);
  const createCanvas = options.createCanvas ?? (() => document.createElement("canvas"));
  const injectedMedia = options.mediaDevices !== undefined;
  let state: BrowserCameraState = Object.freeze({ status: "idle", failure: null });
  let generation = 0;
  let stream: MediaStream | null = null;
  let lifetime: AbortController | null = null;
  let removeTrackListeners: (() => void) | null = null;
  let capturing = false;
  const listeners = new Set<() => void>();
  const setState = (status: BrowserCameraState["status"], failure: CameraFailure | null = null) => {
    state = Object.freeze({ status, failure });
    for (const listener of listeners) {
      try { listener(); } catch { /* Rendering cannot interrupt camera resource cleanup. */ }
    }
  };
  const releaseStream = () => {
    removeTrackListeners?.();
    removeTrackListeners = null;
    const ownedStream = stream;
    stream = null;
    if (ownedStream) {
      if (video.srcObject === ownedStream) {
        try { video.pause(); } catch { /* Tracks must still be stopped. */ }
        video.srcObject = null;
      }
      stopTracks(ownedStream);
    }
  };
  const invalidate = (status: "idle" | "interrupted", failure: CameraFailure | null) => {
    generation += 1;
    lifetime?.abort();
    lifetime = null;
    releaseStream();
    setState(status, failure);
  };
  const ready = () => stream !== null && video.srcObject === stream
    && stream.getVideoTracks().some((track) => track.readyState === "live" && track.enabled && !track.muted)
    && video.readyState >= 2 && Number.isSafeInteger(video.videoWidth) && video.videoWidth > 0
    && Number.isSafeInteger(video.videoHeight) && video.videoHeight > 0;
  const abortedCaptureReason = (): CameraFailure => state.status === "interrupted" ? "interrupted" : "cancelled";

  const waitForFrame = (signal: AbortSignal) => new Promise<void>((resolve, reject) => {
    const tracks = stream?.getVideoTracks() ?? [];
    const cleanup = () => {
      video.removeEventListener("loadeddata", check);
      video.removeEventListener("canplay", check);
      video.removeEventListener("error", fail);
      signal.removeEventListener("abort", cancelled);
      for (const track of tracks) track.removeEventListener("unmute", check);
    };
    const check = () => { if (ready()) { cleanup(); resolve(); } };
    const fail = () => { cleanup(); reject(new BrowserCameraError("capture_failed")); };
    const cancelled = () => { cleanup(); reject(new BrowserCameraError("cancelled")); };
    video.addEventListener("loadeddata", check);
    video.addEventListener("canplay", check);
    video.addEventListener("error", fail, { once: true });
    signal.addEventListener("abort", cancelled, { once: true });
    for (const track of tracks) track.addEventListener("unmute", check);
    if (signal.aborted) cancelled(); else check();
  });

  return {
    subscribe(listener) {
      listeners.add(listener);
      return () => { listeners.delete(listener); };
    },
    getState: () => {
      // track.stop() does not emit `ended`; also detect an externally stopped/replaced source.
      if (state.status === "ready" && (!stream || video.srcObject !== stream
        || !stream.getVideoTracks().some((track) => track.readyState === "live" && track.enabled)))
        invalidate("interrupted", "interrupted");
      return state;
    },
    stop: () => invalidate("idle", null),
    async start(signal) {
      if (signal?.aborted) throw new BrowserCameraError("cancelled");
      if (state.status === "ready" && ready()) return;
      if (state.status === "starting") throw new BrowserCameraError("not_ready");
      if (!mediaDevices || typeof mediaDevices.getUserMedia !== "function"
        || globalThis.isSecureContext === false || (!injectedMedia && globalThis.isSecureContext !== true)) {
        setState("error", "unsupported");
        throw new BrowserCameraError("unsupported");
      }
      invalidate("idle", null);
      const ownGeneration = generation;
      const controller = new AbortController();
      lifetime = controller;
      const cancelStart = () => controller.abort();
      signal?.addEventListener("abort", cancelStart, { once: true });
      if (signal?.aborted) controller.abort();
      setState("starting");
      try {
        // The permission prompt cannot be cancelled through getUserMedia itself.
        // A late successful stream is therefore always explicitly stopped below.
        const requested = Promise.resolve(mediaDevices.getUserMedia({
          audio: false, video: { width: { ideal: width }, height: { ideal: height } },
        })).then((acquired) => {
          if (controller.signal.aborted || ownGeneration !== generation) stopTracks(acquired);
          return acquired;
        });
        const acquired = await abortable(requested, controller.signal);
        if (controller.signal.aborted || ownGeneration !== generation) {
          stopTracks(acquired);
          throw new BrowserCameraError("cancelled");
        }
        stream = acquired;
        // No microphone is used, even if an injected adapter accidentally returns audio.
        for (const track of acquired.getAudioTracks()) track.stop();
        const videoTracks = acquired.getVideoTracks();
        if (!videoTracks.some((track) => track.readyState === "live" && track.enabled))
          throw new BrowserCameraError("device_missing");
        const interrupted = () => {
          if (ownGeneration === generation) invalidate("interrupted", "interrupted");
        };
        for (const track of videoTracks) {
          track.addEventListener("ended", interrupted);
          track.addEventListener("mute", interrupted);
        }
        removeTrackListeners = () => {
          for (const track of videoTracks) {
            track.removeEventListener("ended", interrupted);
            track.removeEventListener("mute", interrupted);
          }
        };
        video.muted = true;
        video.playsInline = true;
        video.srcObject = acquired;
        await abortable(Promise.resolve(video.play()), controller.signal);
        await waitForFrame(controller.signal);
        if (controller.signal.aborted || ownGeneration !== generation || !ready())
          throw new BrowserCameraError("cancelled");
        setState("ready");
      } catch (error) {
        const failure = controller.signal.aborted ? new BrowserCameraError("cancelled") : cameraError(error, "capture_failed");
        if (ownGeneration === generation) {
          controller.abort();
          releaseStream();
          lifetime = null;
          setState(failure.code === "cancelled" ? "idle" : "error", failure.code);
        }
        throw failure;
      } finally {
        signal?.removeEventListener("abort", cancelStart);
      }
    },
    async capture(signal) {
      if (signal.aborted) throw new BrowserCameraError("cancelled");
      if (capturing || state.status !== "ready" || !lifetime || !ready())
        throw new BrowserCameraError("not_ready");
      const ownGeneration = generation;
      const sessionSignal = lifetime.signal;
      const controller = new AbortController();
      const cancelCapture = () => controller.abort();
      signal.addEventListener("abort", cancelCapture, { once: true });
      sessionSignal.addEventListener("abort", cancelCapture, { once: true });
      capturing = true;
      let canvas: HTMLCanvasElement | null = null;
      try {
        if (signal.aborted || sessionSignal.aborted) controller.abort();
        if (controller.signal.aborted) throw new BrowserCameraError("cancelled");
        canvas = createCanvas();
        const scale = Math.min(1, width / video.videoWidth, height / video.videoHeight);
        const encodedWidth = Math.max(1, Math.round(video.videoWidth * scale));
        const encodedHeight = Math.max(1, Math.round(video.videoHeight * scale));
        canvas.width = encodedWidth;
        canvas.height = encodedHeight;
        const context = canvas.getContext("2d");
        if (!context) throw new BrowserCameraError("unsupported");
        const sample = timeReader.read();
        if (!isCaptureTimeReading(sample)) throw new BrowserCameraError("capture_failed");
        // Copy before draw: an encoder, a new profile or the caller cannot restamp these pixels later.
        let reading: CaptureTimeReading = Object.freeze({ ...sample });
        context.drawImage(video, 0, 0, encodedWidth, encodedHeight);
        let completedMono: number;
        try { completedMono = timeReader.monotonicNow(); } catch { completedMono = Number.NaN; }
        const drawElapsed = completedMono - reading.observedMonotonicMs;
        if (reading.clockSyncId !== null && (!Number.isFinite(drawElapsed) || drawElapsed < 0 || drawElapsed > frameTimingBudgetMs))
          reading = Object.freeze({ ...reading, clockSyncId: null, clockUncertaintyMs: null });
        const capturedAt = reading.capturedAt;
        const encoded = new Promise<Blob>((resolve, reject) => {
          canvas!.toBlob((blob) => {
            if (!blob || blob.size === 0 || blob.type !== mimeType) reject(new BrowserCameraError("capture_failed"));
            else resolve(blob);
          }, mimeType, jpegQuality);
        });
        const image = await abortable(encoded, controller.signal);
        if (controller.signal.aborted || generation !== ownGeneration || !ready())
          throw new BrowserCameraError("cancelled");
        const frame: CameraFrame = Object.freeze({ image, capturedAt, reading, width: encodedWidth, height: encodedHeight });
        return frame;
      } catch (error) {
        const abortedReason = sessionSignal.aborted ? abortedCaptureReason() : "cancelled";
        throw controller.signal.aborted ? new BrowserCameraError(abortedReason) : cameraError(error, "capture_failed");
      } finally {
        signal.removeEventListener("abort", cancelCapture);
        sessionSignal.removeEventListener("abort", cancelCapture);
        // Releasing backing pixels also covers cancelled encodes whose callback arrives later.
        if (canvas) { canvas.width = 0; canvas.height = 0; }
        capturing = false;
      }
    },
  };
}
