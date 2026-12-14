import type { LoginSessionView } from "@runners-high/contracts";
import { AuthClientError, type AuthErrorCode, type AuthTransport } from "./transport.ts";

export type AuthPhase = "checking" | "signed_out" | "signing_in" | "signed_in" | "signing_out" | "logout_failed" | "error";
export interface AuthSnapshot {
  readonly phase: AuthPhase;
  readonly session: LoginSessionView | null;
  readonly issue: AuthErrorCode | "session_expired" | null;
  readonly retryAfterSeconds: number | null;
}
export interface AuthClock {
  now(): number;
  set(callback: () => void, delayMs: number): unknown;
  clear(handle: unknown): void;
}
const browserClock: AuthClock = {
  now: () => Date.now(), set: (callback, ms) => setTimeout(callback, ms),
  clear: (handle) => clearTimeout(handle as ReturnType<typeof setTimeout>),
};
const errorInfo = (error: unknown) => error instanceof AuthClientError ? error : new AuthClientError("network_error");

/** Mutation requests are serialized so a late login cannot race a requested logout's cookie update. */
export class AuthController {
  private state: AuthSnapshot = Object.freeze({ phase: "checking", session: null, issue: null, retryAfterSeconds: null });
  private readonly listeners = new Set<() => void>();
  private epoch = 0;
  private disposed = false;
  private read: AbortController | null = null;
  private mutation: Promise<boolean> | null = null;
  private logoutTask: Promise<boolean> | null = null;
  private expiryTimer: unknown = null;
  private refreshTimer: unknown = null;
  constructor(private readonly transport: AuthTransport, private readonly clock: AuthClock = browserClock,
    private readonly keepStudySession = () => false) {}
  getSnapshot = (): AuthSnapshot => this.state;
  subscribe = (listener: () => void): (() => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  private publish(state: AuthSnapshot): void {
    if (this.disposed) return;
    this.state = Object.freeze(state);
    for (const listener of this.listeners) { try { listener(); } catch { /* Views do not change auth outcomes. */ } }
  }
  private cancelReadAndExpiry(): void {
    this.read?.abort(); this.read = null;
    if (this.expiryTimer !== null) { this.clock.clear(this.expiryTimer); this.expiryTimer = null; }
    this.clearRefreshTimer();
  }
  private clearRefreshTimer(): void {
    if (this.refreshTimer !== null) this.clock.clear(this.refreshTimer);
    this.refreshTimer = null;
  }
  private scheduleRefresh(delay: number): void {
    this.clearRefreshTimer();
    this.refreshTimer = this.clock.set(() => {
      this.refreshTimer = null;
      if (this.keepStudySession()) void this.refresh();
      else {
        const remaining = Date.parse(this.state.session?.expiresAt ?? "") - this.clock.now();
        if (remaining > 60_000) this.scheduleRefresh(Math.min(300_000, remaining - 30_000));
      }
    }, delay);
  }
  private current(epoch: number): boolean { return !this.disposed && epoch === this.epoch; }
  private showSession(session: LoginSessionView, epoch: number): void {
    if (!this.current(epoch)) return;
    const remaining = Date.parse(session.expiresAt) - this.clock.now();
    if (!Number.isFinite(remaining) || remaining <= 0) {
      this.publish({ phase: "signed_out", session: null, issue: "session_expired", retryAfterSeconds: null }); return;
    }
    // Freeze a private copy so consumers cannot alter identities or the expiry deadline.
    const stable = structuredClone(session);
    for (const membership of stable.memberships) Object.freeze(membership);
    Object.freeze(stable.memberships); Object.freeze(stable);
    this.publish({ phase: "signed_in", session: stable, issue: null, retryAfterSeconds: null });
    if (!this.current(epoch)) return;
    this.expiryTimer = this.clock.set(() => {
      this.cancelReadAndExpiry();
      this.showSession(stable, ++this.epoch);
    }, Math.min(remaining, 2_147_483_647));
    if (stable.memberships.some(m => m.role === "student") && remaining > 60_000)
      this.scheduleRefresh(Math.min(300_000, remaining - 30_000));
  }
  async refresh(): Promise<boolean> {
    if (this.disposed || this.read || this.mutation || this.logoutTask || this.state.phase === "logout_failed") return false;
    const previous = this.state.phase === "signed_in" && this.state.session?.memberships.some(m => m.role === "student")
      ? this.state.session : null;
    if (previous && Date.parse(previous.expiresAt) <= this.clock.now()) {
      this.cancelReadAndExpiry();
      this.showSession(previous, ++this.epoch);
      return false;
    }
    if (previous) this.clearRefreshTimer(); else { this.epoch++; this.cancelReadAndExpiry(); }
    const epoch = this.epoch;
    const abort = new AbortController(); this.read = abort;
    if (!previous) this.publish({ phase: "checking", session: null, issue: null, retryAfterSeconds: null });
    try {
      const session = await this.transport.session(abort.signal);
      if (!this.current(epoch)) return false;
      this.cancelReadAndExpiry();
      if (session) this.showSession(session, epoch);
      else this.publish({ phase: "signed_out", session: null, issue: previous ? "session_expired" : null, retryAfterSeconds: null });
      return true;
    } catch (error) {
      if (!this.current(epoch)) return false;
      const info = errorInfo(error);
      if (previous) {
        const delay = Math.max(5_000, (info.retryAfterSeconds ?? 0) * 1_000);
        if (this.clock.now() + delay < Date.parse(previous.expiresAt)) this.scheduleRefresh(delay);
      } else this.publish({ phase: "error", session: null, issue: info.code, retryAfterSeconds: info.retryAfterSeconds });
      return false;
    } finally { if (this.read === abort) this.read = null; }
  }
  login(loginId: string, password: string): Promise<boolean> {
    if (this.disposed || this.mutation || this.logoutTask || ["logout_failed", "signing_in", "signing_out"].includes(this.state.phase)) return Promise.resolve(false);
    const epoch = ++this.epoch; this.cancelReadAndExpiry();
    const task = Promise.resolve().then(async () => {
      if (!this.current(epoch)) return false;
      try {
        const session = await this.transport.login(loginId, password);
        if (!this.current(epoch)) return false;
        this.showSession(session, epoch); return this.state.phase === "signed_in";
      } catch (error) {
        if (!this.current(epoch)) return false;
        const info = errorInfo(error);
        this.publish({ phase: ["invalid_input", "invalid_credentials", "too_many_attempts"].includes(info.code) ? "signed_out" : "error",
          session: null, issue: info.code, retryAfterSeconds: info.retryAfterSeconds });
        return false;
      }
    });
    this.mutation = task;
    void task.finally(() => { if (this.mutation === task) this.mutation = null; });
    this.publish({ phase: "signing_in", session: null, issue: null, retryAfterSeconds: null });
    return task;
  }
  logout(): Promise<boolean> {
    if (this.disposed) return Promise.resolve(false);
    if (this.logoutTask) return this.logoutTask;
    if (this.state.phase === "signing_out") return Promise.resolve(false);
    const preceding = this.mutation;
    const epoch = ++this.epoch; this.cancelReadAndExpiry();
    const task = Promise.resolve().then(async () => {
      // Do not abort a sent login and launch logout concurrently: the login may still set a cookie.
      if (preceding) await preceding;
      try {
        await this.transport.logout();
        if (!this.current(epoch)) return false;
        this.publish({ phase: "signed_out", session: null, issue: null, retryAfterSeconds: null }); return true;
      } catch (error) {
        if (!this.current(epoch)) return false;
        const info = errorInfo(error);
        this.publish({ phase: "logout_failed", session: null, issue: info.code, retryAfterSeconds: info.retryAfterSeconds }); return false;
      }
    });
    this.logoutTask = task;
    void task.finally(() => { if (this.logoutTask === task) this.logoutTask = null; });
    this.publish({ phase: "signing_out", session: null, issue: null, retryAfterSeconds: null });
    return task;
  }
  destroy(): void { this.disposed = true; this.epoch++; this.cancelReadAndExpiry(); this.listeners.clear(); }
}
