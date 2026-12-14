import type { CaptureLocks, ExclusiveLease } from "./types";

export type CaptureLockFailure = "unsupported" | "invalid_input" | "cancelled" | "lock_error";
export class CaptureLockError extends Error {
  readonly code: CaptureLockFailure;
  constructor(code: CaptureLockFailure) {
    super(code);
    this.name = "CaptureLockError";
    this.code = code;
  }
}

/** Same-origin exclusion. It does not protect against another native process editing a file. */
export function createBrowserCaptureLocks(manager?: LockManager): CaptureLocks {
  const locks = manager ?? (typeof navigator === "undefined" ? undefined : navigator.locks);
  return {
    tryAcquire(key, signal) {
      if (typeof key !== "string" || key.length < 1 || key.length > 1024
        || [...key].some((character) => character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127))
        return Promise.reject(new CaptureLockError("invalid_input"));
      if (!locks || typeof locks.request !== "function")
        return Promise.reject(new CaptureLockError("unsupported"));
      if (signal?.aborted) return Promise.reject(new CaptureLockError("cancelled"));

      return new Promise<ExclusiveLease | null>((resolve, reject) => {
        let settled = false;
        let released = false;
        let finishHold: () => void = () => undefined;
        const hold = new Promise<void>((finish) => { finishHold = finish; });
        const detach = () => signal?.removeEventListener("abort", onAbort);
        const release = () => {
          if (released) return;
          released = true;
          finishHold();
        };
        const fail = (code: CaptureLockFailure) => {
          if (settled) return;
          settled = true;
          detach();
          release();
          reject(new CaptureLockError(code));
        };
        const onAbort = () => fail("cancelled");
        signal?.addEventListener("abort", onAbort, { once: true });
        if (signal?.aborted) { fail("cancelled"); return; }

        // The Web Locks API forbids `signal` together with `ifAvailable`.
        // Cancel the caller's wait ourselves and immediately relinquish a late grant.
        try {
          void Promise.resolve(locks.request(`runners-high:${key}`, { mode: "exclusive", ifAvailable: true }, (lock) => {
            if (settled || signal?.aborted) {
              fail("cancelled");
              release();
              return;
            }
            settled = true;
            detach();
            if (!lock) { release(); resolve(null); return; }
            // After acquisition, only release() relinquishes the lease. In particular,
            // a write's aborted signal cannot release a lock while native I/O still runs.
            resolve(Object.freeze({ release }));
            return hold;
          })).catch(() => fail("lock_error"));
        } catch {
          fail("lock_error");
        }
      });
    },
  };
}
