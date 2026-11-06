import { randomUUID } from "node:crypto";
import {
  authorizeServiceAccess, hasServiceKeys, isServiceInstant, isServiceRecord, revalidateServiceAccessTime,
  validateRecordedSessionEvent, validateStudyCommandReceipt, validateStudySessionCommand,
  validateStudySessionSnapshot, validateStudySessionState, validateStudySessionQuery,
  type StudyConflictReason, type StudySessionCommandResult,
  type StudySessionFailure, type StudySessionQuery, type StudySessionReadResult,
  type StudySessionSnapshot, type StudySessionStateRecord, type StudySessionView,
} from "@runners-high/contracts";
import type { DeviceAuthorization } from "../observations/intake.js";
import { StudySessionTransactionAbort, type StudySessionRepository } from "./repository.js";

export interface StudySessionPorts {
  readonly clock: { now(): string };
  /** A real adapter verifies the credential and reloads current server records for every request. */
  readonly access: { resolve(credential: unknown, checkedAt: string): Promise<unknown> };
  readonly devices: DeviceAuthorization;
  readonly repository: StudySessionRepository;
}
class Failure extends StudySessionTransactionAbort {
  constructor(readonly result: StudySessionFailure) { super(); }
}
function reject(reason: "invalid_payload" | "unauthorized" | "device_denied"): never {
  throw new Failure({ status: "rejected", reason });
}
function dependency(): never { throw new Failure({ status: "retryable_error", reason: "dependency_failure" }); }
function accessRequest(query: StudySessionQuery) {
  return { action: "study.write", facilityId: query.facilityId, studentId: query.studentId };
}
function canonical(x: unknown): string {
  if (isServiceRecord(x)) return JSON.stringify(Object.keys(x).sort().map((key) => [key, x[key]]));
  return JSON.stringify(x);
}
function initial(query: StudySessionQuery): StudySessionStateRecord {
  return { schemaVersion: 1, facilityId: query.facilityId, studentId: query.studentId, revision: 0, session: null };
}
function stateOf(raw: unknown, query: StudySessionQuery): StudySessionStateRecord {
  const c = validateStudySessionState(raw);
  if (!c.ok || c.value.facilityId !== query.facilityId || c.value.studentId !== query.studentId) return dependency();
  return c.value;
}
function snapshot(state: StudySessionStateRecord, now: string): StudySessionSnapshot {
  const c = validateStudySessionSnapshot({ ...state, observedAt: now });
  return c.ok ? c.value : dependency();
}
/** Server-owned commands. No photo receipt ever creates or resumes a session. */
export class StudySessionService {
  constructor(private readonly ports: StudySessionPorts) {}
  private now(): string {
    const now = this.ports.clock.now();
    return isServiceInstant(now) ? now : dependency();
  }
  private async run<T>(body: () => Promise<T>): Promise<T | StudySessionFailure> {
    try { return await body(); }
    catch (error) { return error instanceof Failure ? error.result : { status: "retryable_error", reason: "dependency_failure" }; }
  }
  private async authorize(query: StudySessionQuery, credential: unknown) {
    const at = this.now();
    let context = await this.ports.access.resolve(credential, at);
    const first = authorizeServiceAccess(context, accessRequest(query), at);
    if (!first.allowed) return reject("unauthorized");
    const request = Object.freeze({ facilityId: query.facilityId, studentId: query.studentId,
      deviceId: query.deviceId, accountId: first.accountId, checkedAt: this.now() });
    const device = await this.ports.devices.authorize(request);
    if (!isServiceRecord(device) || !hasServiceKeys(device, ["status", "binding"])
      || Reflect.ownKeys(device).length !== 2 || device.status !== "verified"
      || !isServiceRecord(device.binding) || canonical(device.binding) !== canonical(request)
      || Reflect.ownKeys(device.binding).length !== Reflect.ownKeys(request).length) return reject("device_denied");
    // Device verification can await I/O; refresh authentication afterward, then check time at commit.
    const refreshedAt = this.now();
    context = await this.ports.access.resolve(credential, refreshedAt);
    const fresh = authorizeServiceAccess(context, accessRequest(query), refreshedAt);
    if (!fresh.allowed || fresh.accountId !== first.accountId) return reject("unauthorized");
    const guard = (now: string) => {
      const d = revalidateServiceAccessTime(context, accessRequest(query), now);
      if (!d.allowed || d.accountId !== first.accountId) reject("unauthorized");
    };
    guard(this.now());
    return { accountId: first.accountId, guard };
  }
  read(input: unknown, credential: unknown): Promise<StudySessionReadResult> {
    return this.run(async () => {
      const parsed = validateStudySessionQuery(input); if (!parsed.ok) return reject("invalid_payload");
      const query = Object.freeze(parsed.value), auth = await this.authorize(query, credential);
      const value = await this.ports.repository.transaction((tx) => {
        const now = this.now(); auth.guard(now);
        return snapshot(stateOf(tx.getState({ facilityId: query.facilityId, studentId: query.studentId }) ?? initial(query), query), now);
      });
      auth.guard(this.now());
      return { status: "ok" as const, snapshot: value };
    });
  }
  command(input: unknown, credential: unknown): Promise<StudySessionCommandResult> {
    return this.run(async () => {
      const parsed = validateStudySessionCommand(input); if (!parsed.ok) return reject("invalid_payload");
      const command = Object.freeze(parsed.value), auth = await this.authorize(command, credential);
      const result = await this.ports.repository.transaction((tx): StudySessionCommandResult => {
        const now = this.now(); auth.guard(now);
        const scope = { facilityId: command.facilityId, studentId: command.studentId };
        const state = stateOf(tx.getState(scope) ?? initial(command), command);
        const current = snapshot(state, now);
        const conflict = (reason: StudyConflictReason): StudySessionCommandResult => ({ status: "conflict", reason, snapshot: current });
        const prior = tx.getCommand(command.commandId);
        if (prior !== null) {
          const c = validateStudySessionCommand(prior.command), receipt = validateStudyCommandReceipt(prior.receipt);
          if (!c.ok || !receipt.ok || receipt.value.commandId !== c.value.commandId) return dependency();
          if (prior.accountId !== auth.accountId || canonical(c.value) !== canonical(command)) return conflict("idempotency_conflict");
          if (receipt.value.appliedRevision > state.revision) return dependency();
          // Return today's state, not the original command's historical snapshot.
          return { status: "duplicate", ...receipt.value, snapshot: current };
        }
        if (command.expectedRevision !== state.revision) return conflict("revision_conflict");
        const previous = state.session;
        if (command.kind === "start") {
          if (previous !== null && previous.state !== "ended") return conflict("invalid_transition");
        } else {
          if (previous === null || previous.sessionId !== command.sessionId) return conflict("session_conflict");
          if (previous.state === "ended" || (command.kind === "pause" && previous.state !== "active")
            || (command.kind === "resume" && previous.state !== "paused")) return conflict("invalid_transition");
          // The authenticated student may END a lost tab/device session to recover. Pause/resume stay with its writer.
          if (command.kind !== "end" && (previous.deviceId !== command.deviceId || previous.writerInstanceId !== command.clientInstanceId))
            return conflict("writer_conflict");
        }
        if (state.revision >= Number.MAX_SAFE_INTEGER
          || (command.kind !== "start" && (previous?.lastSequence ?? 0) >= Number.MAX_SAFE_INTEGER)) return dependency();
        const session: StudySessionView = command.kind === "start"
          ? { sessionId: randomUUID(), deviceId: command.deviceId, writerInstanceId: command.clientInstanceId,
              state: "active", lastSequence: 1, startedAt: now, updatedAt: now, endedAt: null }
          : { ...previous!, state: command.kind === "pause" ? "paused" : command.kind === "resume" ? "active" : "ended",
              lastSequence: previous!.lastSequence + 1, updatedAt: now, endedAt: command.kind === "end" ? now : null };
        const next: StudySessionStateRecord = { ...state, revision: state.revision + 1, session };
        const event = validateRecordedSessionEvent({ schemaVersion: 1, eventId: randomUUID(), sessionId: session.sessionId,
          ...scope, deviceId: session.deviceId, sequence: session.lastSequence, eventRevision: 1, kind: command.kind,
          occurredAt: now, receivedAt: now, reason: { origin: "manual", code: "student_command" },
          // This event originates at the server clock; it does not attest any client's capture timestamp.
          clockSyncId: "server-study-command", clockUncertaintyMs: 0, timeTrust: "verified" });
        if (!event.ok) return dependency();
        const receipt = { commandId: command.commandId, appliedRevision: next.revision,
          sessionId: session.sessionId, eventId: event.value.eventId };
        tx.putState(next); tx.appendEvent(event.value); tx.putCommand({ accountId: auth.accountId, command, receipt });
        auth.guard(this.now());
        return { status: "applied", ...receipt, snapshot: snapshot(next, this.now()) };
      });
      // A dropped/expired response may have committed. Exact command retry discovers it without another transition.
      auth.guard(this.now());
      return result;
    });
  }
}
