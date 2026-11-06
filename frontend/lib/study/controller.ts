import {
  validateStudySessionCommand, validateStudySessionCommandResult, validateStudySessionQuery,
  validateStudySessionReadResult,
  type SessionEventKind, type StudyConflictReason, type StudySessionCommand,
  type StudySessionQuery, type StudySessionSnapshot,
} from "@runners-high/contracts";

export interface StudySessionTransport {
  read(query: StudySessionQuery, signal: AbortSignal): Promise<unknown>;
  command(command: StudySessionCommand, signal: AbortSignal): Promise<unknown>;
}
export type StudentStudyPhase = "signed_out" | "loading" | "ready" | "sending" | "uncertain"
  | "disconnected" | "error" | "unauthorized" | "destroyed";
export type StudentStudyIssue = StudyConflictReason | "connection_failed" | "invalid_response"
  | "unauthorized" | "device_denied" | "invalid_payload" | "dependency_failure" | "invalid_command_id";
export interface StudentStudyState {
  readonly phase: StudentStudyPhase;
  readonly query: StudySessionQuery | null;
  /** Last confirmed server state. It is never optimistic and may be stale outside ready. */
  readonly snapshot: StudySessionSnapshot | null;
  readonly pendingCommand: StudySessionCommand | null;
  readonly issue: StudentStudyIssue | null;
  readonly available: boolean;
  readonly allowedActions: readonly SessionEventKind[];
  readonly controlledElsewhere: boolean;
  /** A lifecycle permission only; camera/model readiness and a cross-tab capture lease are WI-02/03 gates. */
  readonly captureAllowedBySession: boolean;
}
export interface StudyCaptureBinding {
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly clientInstanceId: string;
  readonly sessionId: string;
  readonly sessionRevision: number;
}

function frozen<T>(value: T): T {
  if (value && typeof value === "object") {
    Object.freeze(value);
    for (const nested of Object.values(value)) frozen(nested);
  }
  return value;
}
function sameState(a: StudySessionSnapshot, b: StudySessionSnapshot): boolean {
  const fields = ["sessionId", "deviceId", "writerInstanceId", "state", "lastSequence", "startedAt", "updatedAt", "endedAt"] as const;
  return a.facilityId === b.facilityId && a.studentId === b.studentId && a.revision === b.revision
    && (a.session === null ? b.session === null : b.session !== null && fields.every((key) => a.session![key] === b.session![key]));
}

/**
 * Owns only lifecycle requests/state. It never reads, clears or reassigns a photo/outbox index.
 * Bind a new identity on login/student/device changes. Credentials belong to the transport provider.
 */
export class StudentStudyController {
  private readonly transport: StudySessionTransport;
  private readonly nextCommandId: () => string;
  private generation = 0;
  private readSequence = 0;
  private commandAttempt = 0;
  private commandInFlight = false;
  private readonly requests = new Set<AbortController>();
  private readonly listeners = new Set<() => void>();
  private state: StudentStudyState;

  constructor(options: { transport: StudySessionTransport; nextCommandId: () => string }) {
    this.transport = options.transport;
    this.nextCommandId = options.nextCommandId;
    this.state = frozen({ phase: "signed_out", query: null, snapshot: null, pendingCommand: null,
      issue: null, available: true, allowedActions: [], controlledElsewhere: false, captureAllowedBySession: false });
  }

  getSnapshot = (): StudentStudyState => this.state;
  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  private publish(update: Partial<StudentStudyState>): void {
    const next = { ...this.state, ...update };
    const session = next.snapshot?.session;
    const own = !!session && session.deviceId === next.query?.deviceId
      && session.writerInstanceId === next.query?.clientInstanceId;
    const actionable = next.phase === "ready" && next.available && next.query !== null
      && next.snapshot !== null && next.pendingCommand === null;
    const actions: SessionEventKind[] = [];
    if (actionable) {
      if (!session || session.state === "ended") actions.push("start");
      else {
        if (own) actions.push(session.state === "active" ? "pause" : "resume");
        // A freshly authorized same-student end can recover a session whose original tab/device was lost.
        actions.push("end");
      }
    }
    this.state = frozen({ ...next, allowedActions: actions,
      controlledElsewhere: !!session && session.state !== "ended" && !own,
      captureAllowedBySession: actionable && own && session?.state === "active" });
    for (const listener of this.listeners) listener();
  }

  private invalidate(): void {
    this.generation += 1;
    this.readSequence += 1;
    this.commandAttempt += 1;
    this.commandInFlight = false;
    for (const request of this.requests) request.abort();
    this.requests.clear();
  }

  /** Even rebinding the same IDs is an authorization boundary; no earlier response can re-enable capture. */
  bindIdentity(queryInput: StudySessionQuery | null): void {
    if (this.state.phase === "destroyed") return;
    const checked = queryInput === null ? null : validateStudySessionQuery(queryInput);
    this.invalidate();
    if (checked && !checked.ok) {
      this.publish({ query: null, snapshot: null, pendingCommand: null, phase: "signed_out", issue: "invalid_payload" });
      throw new TypeError("Invalid study identity");
    }
    this.publish({ query: checked?.ok ? checked.value : null, snapshot: null, pendingCommand: null,
      issue: null, phase: queryInput === null ? "signed_out" : this.state.available ? "loading" : "disconnected" });
  }

  /** Visibility/offline hooks stop permission immediately without changing the server's active interval. */
  setAvailable(available: boolean): void {
    if (this.state.phase === "destroyed" || available === this.state.available) return;
    this.invalidate();
    this.publish({ available, phase: this.state.query === null ? "signed_out"
      : this.state.pendingCommand ? "uncertain" : available ? "loading" : "disconnected", issue: null });
  }

  private deny(reason: "unauthorized" | "device_denied"): void {
    this.invalidate();
    this.publish({ phase: "unauthorized", snapshot: null, pendingCommand: null, issue: reason });
  }

  private acceptSnapshot(snapshot: StudySessionSnapshot): boolean {
    const query = this.state.query;
    if (!query || snapshot.facilityId !== query.facilityId || snapshot.studentId !== query.studentId) return false;
    const previous = this.state.snapshot;
    if (previous && snapshot.revision < previous.revision) return true; // Valid stale reply, never rollback.
    if (previous && snapshot.revision === previous.revision) {
      if (!sameState(previous, snapshot)) return false;
      if (snapshot.observedAt < previous.observedAt) return true;
    }
    this.publish({ snapshot });
    return true;
  }

  async refresh(): Promise<void> {
    const query = this.state.query;
    if (!query || !this.state.available || this.state.phase === "destroyed") return;
    const generation = this.generation, sequence = ++this.readSequence;
    const request = new AbortController(); this.requests.add(request);
    this.publish({ phase: this.state.pendingCommand ? (this.commandInFlight ? "sending" : "uncertain") : "loading", issue: null });
    const current = () => generation === this.generation && sequence === this.readSequence;
    try {
      const response = await this.transport.read(query, request.signal);
      if (!current()) return;
      const result = validateStudySessionReadResult(response);
      if (!result.ok) {
        this.publish({ phase: this.state.pendingCommand ? "uncertain" : "error", issue: "invalid_response" }); return;
      }
      const value = result.value;
      if (value.status === "ok") {
        if (!this.acceptSnapshot(value.snapshot)) {
          this.publish({ phase: this.state.pendingCommand ? "uncertain" : "error", issue: "invalid_response" }); return;
        }
        this.publish({ phase: this.state.pendingCommand ? (this.commandInFlight ? "sending" : "uncertain") : "ready", issue: null });
      } else if (value.status === "rejected" && (value.reason === "unauthorized" || value.reason === "device_denied")) {
        this.deny(value.reason);
      } else this.publish({ phase: this.state.pendingCommand ? "uncertain" : "error", issue: value.reason });
    } catch {
      if (current()) this.publish({ phase: this.state.pendingCommand ? "uncertain" : "disconnected", issue: "connection_failed" });
    } finally { this.requests.delete(request); }
  }

  /** False means the UI must not issue that action in its current confirmed lifecycle state. */
  async command(kind: SessionEventKind): Promise<boolean> {
    if (!this.state.allowedActions.includes(kind) || !this.state.query || !this.state.snapshot) return false;
    let commandId: string;
    try { commandId = this.nextCommandId(); } catch {
      this.publish({ phase: "error", issue: "invalid_command_id" }); return false;
    }
    const command = validateStudySessionCommand({ ...this.state.query, schemaVersion: 1, commandId, kind,
      expectedRevision: this.state.snapshot.revision, sessionId: kind === "start" ? null : this.state.snapshot.session?.sessionId });
    if (!command.ok) { this.publish({ phase: "error", issue: "invalid_command_id" }); return false; }
    this.publish({ pendingCommand: command.value, phase: "sending", issue: null });
    await this.sendPending();
    return true;
  }

  async retryPending(): Promise<boolean> {
    if (!this.state.pendingCommand || this.commandInFlight || !this.state.available || this.state.phase === "destroyed"
      || this.state.phase === "unauthorized") return false;
    await this.sendPending();
    return true;
  }

  private async sendPending(): Promise<void> {
    const command = this.state.pendingCommand;
    if (!command || this.commandInFlight || !this.state.available) return;
    const generation = this.generation, attempt = ++this.commandAttempt;
    // Older reads may have observed pre-command state or failed before the command was accepted.
    this.readSequence += 1;
    const request = new AbortController(); this.requests.add(request);
    this.commandInFlight = true;
    this.publish({ phase: "sending", issue: null });
    const current = () => generation === this.generation && attempt === this.commandAttempt
      && this.state.pendingCommand?.commandId === command.commandId;
    try {
      const response = await this.transport.command(command, request.signal);
      if (!current()) return;
      const result = validateStudySessionCommandResult(response);
      if (!result.ok) {
        this.publish({ phase: "uncertain", issue: "invalid_response" }); return;
      }
      const value = result.value;
      if (value.status === "applied" || value.status === "duplicate") {
        const expectedState = command.kind === "pause" ? "paused" : command.kind === "end" ? "ended" : "active";
        const atAppliedRevision = value.snapshot.revision === value.appliedRevision;
        if (value.commandId !== command.commandId || value.appliedRevision !== command.expectedRevision + 1
          || (command.sessionId !== null && value.sessionId !== command.sessionId)
          || (atAppliedRevision && (value.snapshot.session?.sessionId !== value.sessionId
            || value.snapshot.session.state !== expectedState))
          || (atAppliedRevision && command.kind === "start" && (value.snapshot.session?.deviceId !== command.deviceId
            || value.snapshot.session.writerInstanceId !== command.clientInstanceId))
          || !this.acceptSnapshot(value.snapshot)) {
          this.publish({ phase: "uncertain", issue: "invalid_response" }); return;
        }
        this.readSequence += 1;
        this.publish({ pendingCommand: null, phase: "ready", issue: null });
      } else if (value.status === "conflict") {
        if (!this.acceptSnapshot(value.snapshot)) { this.publish({ phase: "uncertain", issue: "invalid_response" }); return; }
        this.readSequence += 1;
        this.publish({ pendingCommand: null, phase: "ready", issue: value.reason });
      } else if (value.status === "rejected") {
        if (value.reason === "unauthorized" || value.reason === "device_denied") this.deny(value.reason);
        else { this.readSequence += 1; this.publish({ pendingCommand: null, phase: "error", issue: value.reason }); }
      } else if (value.status === "retryable_error") this.publish({ phase: "uncertain", issue: value.reason });
    } catch {
      if (current()) this.publish({ phase: "uncertain", issue: "connection_failed" });
    } finally {
      this.requests.delete(request);
      if (generation === this.generation && attempt === this.commandAttempt) this.commandInFlight = false;
    }
  }

  captureBinding(): StudyCaptureBinding | null {
    const { query, snapshot, captureAllowedBySession } = this.state;
    return captureAllowedBySession && query && snapshot?.session
      ? frozen({ ...query, sessionId: snapshot.session.sessionId, sessionRevision: snapshot.revision }) : null;
  }

  destroy(): void {
    if (this.state.phase === "destroyed") return;
    this.invalidate();
    this.publish({ phase: "destroyed", query: null, snapshot: null, pendingCommand: null, issue: null });
    this.listeners.clear();
  }
}
