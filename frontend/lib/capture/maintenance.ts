import type { LocalPhotoStore } from "./types.ts";

export interface PhotoMaintenance {
  run(): Promise<void>;
  stop(): void;
}
/** Startup/resume and daily cleanup. Closing the app necessarily postpones filesystem operations. */
export function startPhotoMaintenance(store: Pick<LocalPhotoStore, "cleanup">, onFailure: () => void,
  intervalMs = 86_400_000): PhotoMaintenance {
  if (!Number.isSafeInteger(intervalMs) || intervalMs < 1 || intervalMs > 2_147_483_647)
    throw new Error("invalid_cleanup_interval");
  let running: Promise<void> | null = null;
  let stopped = false;
  const abort = new AbortController();
  const failed = () => { if (!stopped) { try { onFailure(); } catch { /* Keep scheduling after a notification error. */ } } };
  const run = (): Promise<void> => {
    if (stopped) return Promise.resolve();
    if (running) return running;
    running = Promise.resolve().then(() => store.cleanup(abort.signal)).then((results) => {
      if (results.some((result) => result.status === "failed")) failed();
    }, failed).finally(() => { running = null; });
    return running;
  };
  const timer = globalThis.setInterval(() => { void run(); }, intervalMs);
  const resume = () => { if (document.visibilityState === "visible") void run(); };
  const pageshow = () => { void run(); };
  if (typeof document !== "undefined") document.addEventListener("visibilitychange", resume);
  if (typeof window !== "undefined") window.addEventListener("pageshow", pageshow);
  void run();
  return { run, stop() {
    if (stopped) return;
    stopped = true; abort.abort(); globalThis.clearInterval(timer);
    if (typeof document !== "undefined") document.removeEventListener("visibilitychange", resume);
    if (typeof window !== "undefined") window.removeEventListener("pageshow", pageshow);
  } };
}
