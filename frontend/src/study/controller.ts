import {
  parseLoginSession, parseDeviceRegistrationView, parseDeviceConnectionView, isServiceId,
  type LoginSessionView, type LoginMembership, type DeviceRegistrationView, type DeviceConnectionView, type SessionEventKind,
  type ConnectStudentDeviceRequest,
} from "@runners-high/contracts";
import { StudentStudyController, type StudySessionTransport, type StudentStudyState, type StudyCaptureBinding } from "../../lib/study/controller.ts";
import type { AuthSnapshot } from "../auth/controller.ts";
import { CookieJsonError } from "../shared/cookie-json.ts";
import { createStudyCookieTransport } from "./transport.ts";
import { createStudentDeviceTransport, type StudentDeviceTransport } from "./device-transport.ts";

export interface StudyWorkspaceClock {
  /** Monotonic elapsed milliseconds, not a claim about the server clock. */
  now(): number;
  set(callback: () => void, ms: number): unknown;
  clear(handle: unknown): void;
}
export interface StudyAuthSource { getSnapshot(): AuthSnapshot; subscribe(listener: () => void): () => void; refresh?(): Promise<boolean> }
export type StudyWorkspacePhase = "signed_out" | "checking" | "no_membership" | "connecting" | "connected" | "disconnected" | "error" | "destroyed";
export interface StudyWorkspaceState {
  readonly phase: StudyWorkspacePhase;
  readonly memberships: readonly LoginMembership[];
  readonly selectedMembershipId: string | null;
  readonly issue: string | null;
  readonly connection: DeviceConnectionView | null;
  readonly study: StudentStudyState;
}
interface Options {
  readonly auth: StudyAuthSource;
  readonly studyTransport?: StudySessionTransport;
  readonly deviceTransport?: StudentDeviceTransport;
  readonly clock?: StudyWorkspaceClock;
  readonly nextId?: () => string;
  readonly available?: boolean;
}
const browserClock: StudyWorkspaceClock = {
  now: () => performance.now(), set: (callback, ms) => setTimeout(callback, ms),
  clear: (handle) => clearTimeout(handle as ReturnType<typeof setTimeout>),
};
function freeze<T>(value: T): T {
  if (value && typeof value === "object") { Object.freeze(value); for (const nested of Object.values(value)) freeze(nested); }
  return value;
}
const sameSession = (a: LoginSessionView | null, b: LoginSessionView) => a?.accountId === b.accountId && a.authenticatedAt === b.authenticatedAt;
const scopeKey = (m: LoginMembership) => `${m.membershipId}:${m.facilityId}:${m.studentId}`;

/** Owns authentication, device lease and the existing command controller; it never owns photos. */
export class StudyWorkspaceController {
  private readonly auth: StudyAuthSource;
  private readonly device: StudentDeviceTransport;
  private readonly clock: StudyWorkspaceClock;
  private readonly id: () => string;
  private readonly study: StudentStudyController;
  private readonly listeners = new Set<() => void>();
  private readonly unsubscribeAuth: () => void;
  private readonly beforeLeaseRenewal = new Set<(signal: AbortSignal) => Promise<void>>();
  private readonly unsubscribeStudy: () => void;
  private state: StudyWorkspaceState;
  private session: LoginSessionView | null = null;
  private selected: LoginMembership | null = null;
  private registration: DeviceRegistrationView | null = null;
  private lastConnection: DeviceConnectionView | null = null;
  private writer: string | null = null;
  private registerRequestId: string | null = null;
  private connectRequest: ConnectStudentDeviceRequest | null = null;
  private generation = 0;
  private disposed = false;
  private available: boolean;
  private authReady = false;
  private connectionDeadline = -Infinity;
  private abort: AbortController | null = null;
  private connecting: Promise<void> | null = null;
  private renewTimer: unknown = null;
  private recoveryTimer: unknown = null;
  private recoveryDelay = 1_000;
  private expiryTimer: unknown = null;
  private readonly removeEnvironment: () => void;

  constructor(options: Options) {
    this.auth = options.auth; this.device = options.deviceTransport ?? createStudentDeviceTransport();
    this.clock = options.clock ?? browserClock; this.id = options.nextId ?? (() => crypto.randomUUID());
    this.available = options.available ?? (typeof document === "undefined" || (document.visibilityState !== "hidden" && navigator.onLine));
    this.study = new StudentStudyController({ transport: options.studyTransport ?? createStudyCookieTransport(), nextCommandId: () => this.nextId() });
    this.study.setAvailable(false);
    this.state = freeze({ phase: "signed_out", memberships: [], selectedMembershipId: null, issue: null, connection: null, study: this.study.getSnapshot() });
    this.unsubscribeStudy = this.study.subscribe(() => {
      const study = this.study.getSnapshot();
      if (study.phase === "unauthorized") {
        this.stop();
        this.publish({ phase: "error", connection: null, issue: study.issue, study: this.study.getSnapshot() });
        if (study.issue === "unauthorized") void this.auth.refresh?.();
        this.scheduleRecovery();
      } else {
        this.publish({ study });
        if (study.phase === "uncertain" && this.authorized()) this.scheduleRecovery();
      }
    });
    this.unsubscribeAuth = this.auth.subscribe(() => this.updateAuthentication());
    if (options.available === undefined && typeof document !== "undefined" && typeof window !== "undefined") {
      const update = () => this.setAvailable(document.visibilityState !== "hidden" && navigator.onLine);
      document.addEventListener("visibilitychange", update); window.addEventListener("online", update); window.addEventListener("offline", update);
      this.removeEnvironment = () => { document.removeEventListener("visibilitychange", update); window.removeEventListener("online", update); window.removeEventListener("offline", update); };
    } else this.removeEnvironment = () => {};
    this.updateAuthentication();
  }
  getSnapshot = (): StudyWorkspaceState => this.state;
  subscribe = (listener: () => void): (() => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  subscribeBeforeLeaseRenewal(listener: (signal: AbortSignal) => Promise<void>): () => void {
    this.beforeLeaseRenewal.add(listener);
    return () => { this.beforeLeaseRenewal.delete(listener); };
  }
  private publish(update: Partial<StudyWorkspaceState>): void {
    if (this.disposed) return;
    this.state = freeze({ ...this.state, ...update });
    for (const listener of this.listeners) { try { listener(); } catch { /* A view does not change command authority. */ } }
  }
  private nextId(): string { const value = this.id(); if (!isServiceId(value)) throw new CookieJsonError("invalid_input"); return value; }
  private clearTimers(): void {
    for (const handle of [this.renewTimer, this.expiryTimer]) if (handle !== null) this.clock.clear(handle);
    this.renewTimer = this.expiryTimer = null;
  }
  private stop(): void {
    this.generation++; this.abort?.abort(); this.abort = null; this.connecting = null;
    this.clearTimers(); this.clearRecovery(); this.connectionDeadline = -Infinity; this.study.setAvailable(false);
  }
  private clearRecovery(): void {
    if (this.recoveryTimer !== null) this.clock.clear(this.recoveryTimer);
    this.recoveryTimer = null;
  }
  private scheduleRecovery(): void {
    if (this.recoveryTimer !== null || !this.authReady || !this.available || this.disposed || !this.selected) return;
    const delay = this.recoveryDelay;
    this.recoveryDelay = Math.min(30_000, delay * 2);
    this.recoveryTimer = this.clock.set(() => {
      this.recoveryTimer = null;
      if (this.authorized()) void this.study.retryPending();
      else void this.connect();
    }, delay);
  }
  private clearIdentity(): void {
    this.stop(); this.session = null; this.selected = null; this.registration = null; this.writer = null;
    this.lastConnection = null;
    this.registerRequestId = null; this.connectRequest = null; this.study.bindIdentity(null);
  }
  private updateAuthentication(): void {
    if (this.disposed) return;
    const auth = this.auth.getSnapshot(); this.authReady = false;
    if (auth.phase !== "signed_in" || !auth.session) {
      if (auth.phase === "checking" || auth.phase === "error") {
        // A permission refresh suspends but does not discard an uncertain command.
        this.stop(); this.publish({ phase: auth.phase === "checking" ? "checking" : "error", issue: auth.issue, connection: null });
      } else {
        this.clearIdentity(); this.publish({ phase: "signed_out", memberships: [], selectedMembershipId: null, issue: auth.issue, connection: null });
      }
      return;
    }
    const session = parseLoginSession(auth.session);
    if (!session) { this.clearIdentity(); this.publish({ phase: "error", issue: "invalid_response", memberships: [], selectedMembershipId: null, connection: null }); return; }
    const memberships = session.memberships.filter((m) => m.role === "student" && m.studentId !== null);
    const same = sameSession(this.session, session);
    if (!same) this.clearIdentity();
    this.session = freeze(structuredClone(session)); this.authReady = true;
    const prior = this.selected;
    const selected = memberships.find((m) => m.membershipId === prior?.membershipId && scopeKey(m) === scopeKey(prior)) ?? memberships[0] ?? null;
    if (!selected) {
      this.stop(); this.selected = null; this.registration = null; this.lastConnection = null; this.writer = null; this.study.bindIdentity(null);
      this.publish({ phase: "no_membership", memberships, selectedMembershipId: null, connection: null, issue: null }); return;
    }
    if (!prior || scopeKey(prior) !== scopeKey(selected)) this.changeSelection(selected);
    this.publish({ memberships, selectedMembershipId: selected.membershipId, issue: null });
    if (!this.available) this.publish({ phase: "disconnected", connection: null });
    else if (!this.authorized() && this.recoveryTimer === null) void this.connect();
  }
  private changeSelection(member: LoginMembership): void {
    this.stop(); this.selected = freeze({ ...member }); this.registration = null; this.writer = null;
    this.lastConnection = null;
    this.registerRequestId = null; this.connectRequest = null; this.study.bindIdentity(null);
    this.publish({ selectedMembershipId: member.membershipId, connection: null, issue: null });
  }
  selectMembership(id: string): void {
    if (!this.authReady || this.disposed) return;
    const member = this.state.memberships.find((m) => m.membershipId === id); if (!member || member.membershipId === this.selected?.membershipId) return;
    this.changeSelection(member); if (this.available) void this.connect();
  }
  setAvailable(available: boolean): void {
    if (this.disposed || available === this.available) return;
    this.available = available;
    if (!available) { this.stop(); this.publish({ phase: this.selected ? "disconnected" : this.state.phase, connection: null, issue: null }); }
    else if (this.authReady && this.selected) void this.connect();
  }
  connect(): Promise<void> { return this.connectDevice(false); }
  private closeConnection(issue: string, phase: "disconnected" | "error"): void {
    this.clearTimers(); this.connectionDeadline = -Infinity; this.study.setAvailable(false);
    this.publish({ phase, connection: null, issue });
  }
  private connectDevice(renewing: boolean): Promise<void> {
    if (this.disposed || !this.authReady || !this.available || !this.selected || !this.session) return Promise.resolve();
    if (this.connecting) return this.connecting;
    if (!renewing) { this.clearRecovery(); this.study.setAvailable(false); this.clearTimers(); this.connectionDeadline = -Infinity; this.publish({ phase: "connecting", connection: null, issue: null }); }
    const epoch = this.generation; const member = this.selected; const controller = new AbortController(); this.abort = controller;
    const current = () => !this.disposed && epoch === this.generation && this.authReady && this.available && this.selected === member && !controller.signal.aborted;
    const scope = { facilityId: member.facilityId, studentId: member.studentId! };
    const task = Promise.resolve().then(async () => {
      try {
        if (!current()) return;
        if (!this.registration) {
          const requestId = this.registerRequestId ??= this.nextId();
          const raw = await this.device.register({ ...scope, requestId }, controller.signal); if (!current()) return;
          const registration = parseDeviceRegistrationView(raw);
          if (!registration || registration.facilityId !== scope.facilityId || registration.studentId !== scope.studentId
            || (this.lastConnection?.deviceId === registration.deviceId && (registration.registrationRevision < this.lastConnection.registrationRevision
              || registration.checkedAt < this.lastConnection.checkedAt))) throw new CookieJsonError("invalid_response");
          // A validated terminal view acknowledges the request, without reopening the registration.
          // The next explicit attempt can use a new request ID; uncertain/foreign views cannot.
          this.registerRequestId = null;
          if (registration.status !== "active") { this.closeConnection(`registration_${registration.status}`, "disconnected"); return; }
          if (this.lastConnection && this.lastConnection.deviceId !== registration.deviceId) { this.lastConnection = null; this.writer = null; }
          this.registration = freeze(registration);
        }
        if (renewing && this.beforeLeaseRenewal.size > 0) {
          await Promise.all([...this.beforeLeaseRenewal].map(listener => listener(controller.signal)));
          if (!current()) return;
          if (!this.authorized()) {
            this.closeConnection("connection_expired", "disconnected"); this.scheduleRecovery(); return;
          }
        }
        const registration = this.registration;
        const renewal = renewing ? this.lastConnection?.connectionRevision : undefined;
        if (renewing && renewal === undefined) throw new CookieJsonError("invalid_response");
        // An uncertain automatic request must never turn into an explicit reconnect with the same ID.
        if (!this.connectRequest || this.connectRequest.renewalOfConnectionRevision !== renewal) {
          this.connectRequest = freeze({ ...scope, requestId: this.nextId(), expectedRegistrationRevision: registration.registrationRevision,
            ...(renewal === undefined ? {} : { renewalOfConnectionRevision: renewal }) });
        }
        const started = this.clock.now();
        const raw = await this.device.connect(registration.deviceId, this.connectRequest, controller.signal);
        if (!current()) return;
        const connection = parseDeviceConnectionView(raw);
        if (!connection || connection.facilityId !== scope.facilityId || connection.studentId !== scope.studentId || connection.deviceId !== registration.deviceId
          || connection.registrationRevision !== registration.registrationRevision || connection.expiresAt > registration.expiresAt
          || (this.lastConnection && (connection.connectionRevision < this.lastConnection.connectionRevision || connection.checkedAt < this.lastConnection.checkedAt))) throw new CookieJsonError("invalid_response");
        const elapsed = this.clock.now() - started;
        const remaining = Date.parse(connection.expiresAt) - Date.parse(connection.checkedAt) - elapsed;
        if (!Number.isFinite(elapsed) || elapsed < 0 || !Number.isFinite(remaining)) throw new CookieJsonError("invalid_response");
        this.connectRequest = null; this.lastConnection = freeze(connection);
        if (connection.status !== "connected" || remaining <= 0) {
          this.closeConnection(connection.status === "disconnected" ? "connection_disconnected" : "connection_expired", "disconnected");
          this.scheduleRecovery(); return;
        }
        this.clearTimers(); this.connectionDeadline = this.clock.now() + remaining;
        if (!this.writer) this.writer = this.nextId();
        const query = { ...scope, deviceId: registration.deviceId, clientInstanceId: this.writer };
        const previous = this.study.getSnapshot().query;
        if (!previous || Object.keys(query).some((key) => query[key as keyof typeof query] !== previous[key as keyof typeof previous])) this.study.bindIdentity(query);
        this.study.setAvailable(true); this.publish({ phase: "connected", issue: null, connection });
        this.expiryTimer = this.clock.set(() => {
          if (!current()) return;
          this.stop(); this.publish({ phase: "disconnected", connection: null, issue: "connection_expired" }); this.scheduleRecovery();
        }, remaining);
        // Renewal is a connection lease operation; it never creates a study event.
        // Start the capture handover shortly before the midpoint so a stream
        // whose lifetime is half the lease still has time to record a valid STOP.
        const lead = this.beforeLeaseRenewal.size ? Math.min(10_000, Math.floor(remaining / 20)) : 0;
        this.renewTimer = this.clock.set(() => { this.renewTimer = null; if (current()) void this.connectDevice(true); }, Math.max(1, Math.floor(remaining / 2) - lead));
        if (!renewing) {
          await this.study.refresh();
          if (!current()) return;
          const phase = this.study.getSnapshot().phase;
          if (phase === "disconnected" || phase === "error") {
            this.closeConnection(this.study.getSnapshot().issue ?? "connection_failed", "error"); this.scheduleRecovery();
            return;
          }
        }
        if (!this.study.getSnapshot().pendingCommand) this.recoveryDelay = 1_000;
      } catch (error) {
        if (!current()) return;
        const code = error instanceof CookieJsonError ? error.code : "network_error";
        if (error instanceof CookieJsonError && error.status !== null) { this.registerRequestId = null; this.connectRequest = null; }
        // Keep the known registration. A denied connection may mean an administrator revoked
        // the device, so recovery must not create another registration for the same browser.
        this.closeConnection(code, "error");
        if (code === "unauthenticated") void this.auth.refresh?.();
        if (["network_error", "timeout", "temporarily_unavailable", "unauthenticated", "csrf_rejected",
          "proof_required", "device_denied", "version_conflict", "registration_expired", "capacity_exceeded", "not_connected"].includes(code)
          || error instanceof CookieJsonError && (error.status ?? 0) >= 500) this.scheduleRecovery();
      } finally {
        if (this.abort === controller) this.abort = null;
        if (this.connecting === task) this.connecting = null;
      }
    });
    this.connecting = task; return task;
  }
  private authorized(): boolean {
    const now = this.clock.now();
    if (!this.authReady || !this.available || this.disposed || !Number.isFinite(now) || now >= this.connectionDeadline) {
      this.study.setAvailable(false); return false;
    }
    return true;
  }
  async refresh(): Promise<void> { if (this.authorized()) await this.study.refresh(); else await this.connect(); }
  command(kind: SessionEventKind): Promise<boolean> { return this.authorized() ? this.study.command(kind) : Promise.resolve(false); }
  retryPending(): Promise<boolean> { return this.authorized() ? this.study.retryPending() : Promise.resolve(false); }
  captureBinding(): StudyCaptureBinding | null { return this.authorized() ? this.study.captureBinding() : null; }
  destroy(): void {
    if (this.disposed) return;
    this.stop(); this.unsubscribeAuth(); this.unsubscribeStudy(); this.removeEnvironment(); this.study.destroy();
    this.publish({ phase: "destroyed", memberships: [], selectedMembershipId: null, connection: null, issue: null, study: this.study.getSnapshot() });
    this.disposed = true; this.listeners.clear(); this.beforeLeaseRenewal.clear();
  }
}
