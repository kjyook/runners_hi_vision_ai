import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceValidation,
} from "./identity.js";

export type SessionEventKind = "start" | "pause" | "resume" | "end";
export type SessionEventOrigin = "manual" | "automatic" | "unknown";
export type SessionTimeTrust = "verified" | "unverified";
export interface SessionEventReason {
  readonly origin: SessionEventOrigin;
  /** Producer-supplied code, not a diagnosis or permission to take a break. */
  readonly code: string | null;
}
/** Client transport. Membership, device registration and session ownership require server verification. */
export interface SessionEventSubmission {
  readonly schemaVersion: 1;
  readonly eventId: string;
  readonly sessionId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  /** One-based event position within this session; corrections retain the original position. */
  readonly sequence: number;
  readonly eventRevision: number;
  readonly kind: SessionEventKind;
  readonly occurredAt: string;
  readonly reason: SessionEventReason;
  readonly clockSyncId: string | null;
  readonly clockUncertaintyMs: number | null;
}
export interface SessionServerReceipt {
  readonly receivedAt: string;
  /** Server assessment, never copied from a client boolean. */
  readonly timeTrust: SessionTimeTrust;
}
export interface RecordedSessionEvent extends SessionEventSubmission, SessionServerReceipt {}

const eventKeys = ["schemaVersion", "eventId", "sessionId", "facilityId", "studentId", "deviceId",
  "sequence", "eventRevision", "kind", "occurredAt", "reason", "clockSyncId", "clockUncertaintyMs"] as const;
const receiptKeys = ["receivedAt", "timeTrust"] as const;
const positiveInteger = (value: unknown): value is number => typeof value === "number" && Number.isSafeInteger(value) && value > 0;
const eventKinds: readonly string[] = ["start", "pause", "resume", "end"];
const origins: readonly string[] = ["manual", "automatic", "unknown"];
function isReason(value: unknown): value is SessionEventReason {
  return isServiceRecord(value) && hasServiceKeys(value, ["origin", "code"])
    && typeof value.origin === "string" && origins.includes(value.origin)
    && (value.code === null || isServiceId(value.code));
}
function copySubmission(value: SessionEventSubmission): SessionEventSubmission {
  return {
    schemaVersion: 1, eventId: value.eventId, sessionId: value.sessionId, facilityId: value.facilityId,
    studentId: value.studentId, deviceId: value.deviceId, sequence: value.sequence, eventRevision: value.eventRevision,
    kind: value.kind, occurredAt: value.occurredAt, reason: { origin: value.reason.origin, code: value.reason.code },
    clockSyncId: value.clockSyncId, clockUncertaintyMs: value.clockUncertaintyMs,
  };
}
export function validateSessionEventSubmission(value: unknown): ServiceValidation<SessionEventSubmission> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, eventKeys) || value.schemaVersion !== 1)
    return { ok: false, issues: [{ code: "invalid_shape", path: "sessionEvent" }] };
  if (![value.eventId, value.sessionId, value.facilityId, value.studentId, value.deviceId].every(isServiceId)
    || !(value.clockSyncId === null || isServiceId(value.clockSyncId)))
    return { ok: false, issues: [{ code: "invalid_id", path: "sessionEvent" }] };
  if (!positiveInteger(value.sequence) || !positiveInteger(value.eventRevision)
    || typeof value.kind !== "string" || !eventKinds.includes(value.kind) || !isReason(value.reason))
    return { ok: false, issues: [{ code: "invalid_shape", path: "sessionEvent" }] };
  if (!isServiceInstant(value.occurredAt))
    return { ok: false, issues: [{ code: "invalid_time", path: "sessionEvent.occurredAt" }] };
  if (!(value.clockUncertaintyMs === null || (typeof value.clockUncertaintyMs === "number"
    && Number.isSafeInteger(value.clockUncertaintyMs) && value.clockUncertaintyMs >= 0))
    || ((value.clockSyncId === null) !== (value.clockUncertaintyMs === null)))
    return { ok: false, issues: [{ code: "invalid_shape", path: "sessionEvent.clock" }] };
  return { ok: true, value: copySubmission(value as unknown as SessionEventSubmission) };
}
export function validateRecordedSessionEvent(value: unknown): ServiceValidation<RecordedSessionEvent> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, [...eventKeys, ...receiptKeys]))
    return { ok: false, issues: [{ code: "invalid_shape", path: "recordedSessionEvent" }] };
  const payload: Record<string, unknown> = {};
  for (const key of eventKeys) payload[key] = value[key];
  const submission = validateSessionEventSubmission(payload);
  if (!submission.ok) return submission;
  if (!isServiceInstant(value.receivedAt) || (value.timeTrust !== "verified" && value.timeTrust !== "unverified"))
    return { ok: false, issues: [{ code: "invalid_time", path: "recordedSessionEvent.receipt" }] };
  // Only measured, server-checked clocks can enter a trusted timeline. No threshold is invented here.
  if (value.timeTrust === "verified" && (submission.value.clockSyncId === null || submission.value.occurredAt > value.receivedAt))
    return { ok: false, issues: [{ code: "invalid_time", path: "recordedSessionEvent.timeTrust" }] };
  return { ok: true, value: { ...submission.value, receivedAt: value.receivedAt, timeTrust: value.timeTrust } };
}
/** The caller must supply receipt data from the server, after authentication and ownership checks. */
export function recordSessionEvent(submissionInput: unknown, receiptInput: unknown): ServiceValidation<RecordedSessionEvent> {
  const submission = validateSessionEventSubmission(submissionInput);
  if (!submission.ok) return submission;
  if (!isServiceRecord(receiptInput) || !hasServiceKeys(receiptInput, receiptKeys))
    return { ok: false, issues: [{ code: "invalid_shape", path: "sessionReceipt" }] };
  return validateRecordedSessionEvent({ ...submission.value, receivedAt: receiptInput.receivedAt, timeTrust: receiptInput.timeTrust });
}

export interface SessionSelectionOptions { readonly sessionId: string; readonly dataCutoff: string }
export type SessionSelectionFailureReason = "invalid_input" | "conflicting_event" | "identity_conflict" | "sequence_conflict";
export interface SelectedSessionEvents {
  readonly status: "selected";
  readonly sessionId: string;
  readonly dataCutoff: string;
  readonly events: readonly RecordedSessionEvent[];
  readonly duplicateDeliveries: number;
  readonly excludedAfterCutoff: number;
  readonly supersededRevisions: number;
}
export interface UnresolvedSessionEvents {
  readonly status: "unresolved";
  readonly reason: SessionSelectionFailureReason;
  readonly eventIds: readonly string[];
}
export type SessionEventSelection = SelectedSessionEvents | UnresolvedSessionEvents;
function validOptions(input: unknown): input is SessionSelectionOptions {
  return isServiceRecord(input) && hasServiceKeys(input, ["sessionId", "dataCutoff"])
    && isServiceId(input.sessionId) && isServiceInstant(input.dataCutoff);
}
function failure(reason: SessionSelectionFailureReason, eventIds: readonly string[] = []): UnresolvedSessionEvents {
  return { status: "unresolved", reason, eventIds: [...new Set(eventIds)].sort() };
}
function identityKey(event: RecordedSessionEvent): string {
  return JSON.stringify([event.sessionId, event.facilityId, event.studentId, event.deviceId, event.sequence]);
}
function sessionIdentityKey(event: RecordedSessionEvent): string {
  return JSON.stringify([event.facilityId, event.studentId, event.deviceId]);
}
function contentKey(event: RecordedSessionEvent): string {
  // receivedAt can differ across retransmissions. All other fields, including server time assessment, must agree.
  return JSON.stringify({ ...copySubmission(event), timeTrust: event.timeTrust });
}
/**
 * Select the highest revision received at or before the cutoff, independent of input order or outcome.
 * A same-ID/same-revision conflict is never resolved by choosing a later or more favorable payload.
 * This is a pure read model, not durable ingest or authorization.
 */
export function selectSessionEventRevisions(recordsInput: readonly unknown[], optionsInput: SessionSelectionOptions): SessionEventSelection {
  if (!Array.isArray(recordsInput) || !validOptions(optionsInput)) return failure("invalid_input");
  const groups = new Map<string, RecordedSessionEvent[]>();
  let excludedAfterCutoff = 0;
  for (const input of recordsInput) {
    const checked = validateRecordedSessionEvent(input);
    if (!checked.ok) return failure("invalid_input");
    const event = checked.value;
    if (event.receivedAt > optionsInput.dataCutoff) {
      if (event.sessionId === optionsInput.sessionId) excludedAfterCutoff += 1;
      continue;
    }
    const group = groups.get(event.eventId) ?? [];
    group.push(event); groups.set(event.eventId, group);
  }
  const events: RecordedSessionEvent[] = [];
  let duplicateDeliveries = 0;
  let supersededRevisions = 0;
  for (const [eventId, group] of groups) {
    if (!group.some((event) => event.sessionId === optionsInput.sessionId)) continue;
    if (new Set(group.map(identityKey)).size !== 1) return failure("identity_conflict", [eventId]);
    const revisions = new Map<number, RecordedSessionEvent>();
    for (const event of group) {
      const previous = revisions.get(event.eventRevision);
      if (previous) {
        if (contentKey(previous) !== contentKey(event)) return failure("conflicting_event", [eventId]);
        duplicateDeliveries += 1;
        if (event.receivedAt < previous.receivedAt) revisions.set(event.eventRevision, event);
      } else revisions.set(event.eventRevision, event);
    }
    const selectedRevision = Math.max(...revisions.keys());
    events.push(revisions.get(selectedRevision)!);
    supersededRevisions += revisions.size - 1;
  }
  events.sort((a, b) => a.sequence - b.sequence || a.eventId.localeCompare(b.eventId));
  if (new Set(events.map(sessionIdentityKey)).size > 1) return failure("identity_conflict", events.map((event) => event.eventId));
  for (let i = 1; i < events.length; i += 1) {
    if (events[i - 1]!.sequence === events[i]!.sequence)
      return failure("sequence_conflict", [events[i - 1]!.eventId, events[i]!.eventId]);
  }
  return { status: "selected", sessionId: optionsInput.sessionId, dataCutoff: optionsInput.dataCutoff,
    events, duplicateDeliveries, excludedAfterCutoff, supersededRevisions };
}

export type StudySessionState = "inactive" | "active" | "paused" | "ended" | "unknown";
export type StudySessionIssueCode = SessionSelectionFailureReason | "missing_start" | "missing_event"
  | "unverified_event_time" | "non_monotonic_event_time" | "invalid_transition" | "session_end_unknown";
export interface StudySessionIssue { readonly code: StudySessionIssueCode; readonly eventId: string | null }
export interface StudySessionInterval {
  readonly state: "active" | "paused" | "unknown";
  readonly start: string;
  /** Exclusive end. Null is unresolved/open, never an invented end or elapsed study time. */
  readonly end: string | null;
  readonly sourceEventIds: readonly string[];
}
export interface StudySessionReplay {
  readonly sessionId: string;
  readonly dataCutoff: string;
  readonly status: "resolved" | "limited" | "unresolved";
  readonly state: StudySessionState;
  readonly identity: { readonly facilityId: string; readonly studentId: string; readonly deviceId: string } | null;
  readonly selectedEvents: readonly RecordedSessionEvent[];
  readonly intervals: readonly StudySessionInterval[];
  readonly issues: readonly StudySessionIssue[];
  readonly endStatus: "explicit_end" | "session_end_unknown" | "no_start";
  readonly lastTrustedEventAt: string | null;
  readonly duplicateDeliveries: number;
  readonly excludedAfterCutoff: number;
  readonly supersededRevisions: number;
}
/**
 * Reconstruct event facts only. A pause is not an authorized break; its original reason stays on the event.
 * A missing event or untrusted clock poisons the open segment; no later event retroactively fills that gap.
 * Open intervals require the session/heartbeat consumer's continuity checks before use as learning coverage.
 */
export function replayStudySession(records: readonly unknown[], options: SessionSelectionOptions): StudySessionReplay {
  const selection = selectSessionEventRevisions(records, options);
  const unresolved = (code: StudySessionIssueCode): StudySessionReplay => ({
    sessionId: isServiceRecord(options) && isServiceId(options.sessionId) ? options.sessionId : "unresolved",
    dataCutoff: isServiceRecord(options) && isServiceInstant(options.dataCutoff) ? options.dataCutoff : "unverified",
    status: "unresolved", state: "unknown", identity: null, selectedEvents: [], intervals: [],
    issues: [{ code, eventId: null }], endStatus: "no_start", lastTrustedEventAt: null,
    duplicateDeliveries: 0, excludedAfterCutoff: 0, supersededRevisions: 0,
  });
  if (selection.status === "unresolved") return unresolved(selection.reason);
  const events = selection.events;
  const first = events[0];
  if (!first) return { ...unresolved("missing_start"), duplicateDeliveries: selection.duplicateDeliveries,
    excludedAfterCutoff: selection.excludedAfterCutoff, supersededRevisions: selection.supersededRevisions };
  const intervals: StudySessionInterval[] = [];
  const issues: StudySessionIssue[] = [];
  let state: StudySessionState = "inactive";
  let open: { state: "active" | "paused" | "unknown"; start: string; eventId: string } | null = null;
  let previousSequence = 0;
  let lastTrustedEventAt: string | null = null;
  let broken = false;
  let sawStart = false;
  let sawEnd = false;
  const issue = (code: StudySessionIssueCode, eventId: string | null) => {
    issues.push({ code, eventId }); broken = true; state = "unknown";
    if (open) open.state = "unknown";
  };
  const close = (at: string, eventId: string) => {
    if (open && open.start < at) intervals.push({ state: open.state, start: open.start, end: at, sourceEventIds: [open.eventId, eventId] });
    open = null;
  };
  for (const event of events) {
    if (previousSequence === 0 && (event.sequence !== 1 || event.kind !== "start")) issue("missing_start", event.eventId);
    else if (event.sequence !== previousSequence + 1) issue("missing_event", event.eventId);
    previousSequence = event.sequence;
    if (event.timeTrust !== "verified") { issue("unverified_event_time", event.eventId); continue; }
    if (lastTrustedEventAt !== null && event.occurredAt < lastTrustedEventAt) {
      issue("non_monotonic_event_time", event.eventId); continue;
    }
    lastTrustedEventAt = event.occurredAt;
    if (broken) {
      if (event.kind === "end") { close(event.occurredAt, event.eventId); sawEnd = true; }
      else if (open === null && !sawEnd) open = { state: "unknown", start: event.occurredAt, eventId: event.eventId };
      continue;
    }
    const validTransition = (state === "inactive" && event.kind === "start")
      || (state === "active" && (event.kind === "pause" || event.kind === "end"))
      || (state === "paused" && (event.kind === "resume" || event.kind === "end"));
    if (!validTransition) { issue("invalid_transition", event.eventId); continue; }
    close(event.occurredAt, event.eventId);
    if (event.kind === "start") sawStart = true;
    if (event.kind === "end") { state = "ended"; sawEnd = true; }
    else {
      state = event.kind === "pause" ? "paused" : "active";
      open = { state, start: event.occurredAt, eventId: event.eventId };
    }
  }
  if (open) intervals.push({ state: open.state, start: open.start, end: null, sourceEventIds: [open.eventId] });
  const endStatus = sawEnd ? "explicit_end" : sawStart ? "session_end_unknown" : "no_start";
  if (endStatus === "session_end_unknown") issues.push({ code: "session_end_unknown", eventId: null });
  return { sessionId: selection.sessionId, dataCutoff: selection.dataCutoff,
    status: issues.length ? "limited" : "resolved", state: broken ? "unknown" : state,
    identity: { facilityId: first.facilityId, studentId: first.studentId, deviceId: first.deviceId },
    selectedEvents: events, intervals, issues, endStatus, lastTrustedEventAt,
    duplicateDeliveries: selection.duplicateDeliveries, excludedAfterCutoff: selection.excludedAfterCutoff,
    supersededRevisions: selection.supersededRevisions };
}
