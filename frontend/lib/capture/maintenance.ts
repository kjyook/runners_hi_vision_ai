import type { LocalPhotoStore } from "./types.ts";

export interface PhotoMaintenance {
  run(): Promise<void>;
  stop(): void;
}
/** A hidden tab and a restored page can both notify the same return. Consume it once. */
export function onPhotoPageReturn(onReturn: () => void): () => void {
  const doc = typeof document === "undefined" ? null : document;
  const win = typeof window === "undefined" ? null : window;
  let away = doc?.visibilityState === "hidden";
  const hide = () => { away = true; };
  const show = () => {
    if (!away || doc?.visibilityState === "hidden") return;
    away = false;
    onReturn();
  };
  const visibility = () => { if (doc?.visibilityState === "hidden") hide(); else show(); };
  doc?.addEventListener("visibilitychange", visibility);
  win?.addEventListener("pagehide", hide);
  win?.addEventListener("pageshow", show);
  return () => {
    doc?.removeEventListener("visibilitychange", visibility);
    win?.removeEventListener("pagehide", hide);
    win?.removeEventListener("pageshow", show);
  };
}

/** Owns a cancellable cleanup pass. The authenticated host chooses when to run it. */
export function createPhotoMaintenance(store: Pick<LocalPhotoStore, "cleanup">, onFailure: () => void): PhotoMaintenance {
  let running: Promise<void> | null = null;
  let stopped = false;
  const abort = new AbortController();
  const failed = () => { if (!stopped) { try { onFailure(); } catch { /* A failed notification must not prevent a later retry. */ } } };
  const run = (): Promise<void> => {
    if (stopped) return Promise.resolve();
    if (running) return running;
    running = Promise.resolve().then(() => store.cleanup(abort.signal)).then((results) => {
      if (results.some((result) => result.status === "failed")) failed();
    }, failed).finally(() => { running = null; });
    return running;
  };
  return { run, stop() {
    stopped = true;
    abort.abort();
  } };
}
