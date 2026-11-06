import {
  authorizeServiceAccess, hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  recordSessionEvent, validateCaptureSubmission, validateObservationRevision,
  validateObservationSubmission, validateRecordedSessionEvent, validateSessionEventSubmission,
  validateStoredCapture,
  type CaptureSubmission, type ObservationRevision, type ObservationSubmission,
  type RecordedSessionEvent, type ServiceContractIssue, type SessionEventSubmission,
  type StoredCapture,
} from "@runners-high/contracts";

export interface ObservationScope {
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
}
export interface ObservationEnvelope {
  readonly scope: ObservationScope;
  readonly submission: ObservationSubmission;
}
export interface ScopedObservation {
  readonly scope: ObservationScope;
  readonly revision: ObservationRevision;
  readonly captureLink: "pending_capture" | "linked" | "scope_conflict";
  /** Prevent later metadata arrival from making an earlier cutoff appear linked retroactively. */
  readonly captureReceivedAt: string | null;
}
export interface IntakeClock { now(): string }
export interface DeviceAuthorizationRequest extends ObservationScope {
  readonly accountId: string;
  readonly checkedAt: string;
}
export type DeviceAuthorizationDecision =
  | { readonly status: "verified"; readonly binding: DeviceAuthorizationRequest }
  | { readonly status: "denied" | "unverified" };
/** A real adapter must consult current registration/revocation, not trust client device IDs. */
export interface DeviceAuthorization {
  authorize(request: DeviceAuthorizationRequest): Promise<unknown>;
}
export interface AttributionContext { readonly accountId: string; readonly receivedAt: string }
export interface CaptureAttribution {
  readonly scope: ObservationScope;
  readonly captureId: string;
  readonly capturedAt: string;
  readonly sessionId: string | null;
  readonly associationStatus: StoredCapture["associationStatus"];
  readonly assignmentRevision: string | null;
  readonly timeTrust: StoredCapture["timeTrust"];
}
export interface SessionEventAttribution {
  readonly scope: ObservationScope;
  readonly eventId: string;
  readonly sessionId: string;
  readonly occurredAt: string;
  readonly timeTrust: RecordedSessionEvent["timeTrust"];
}
/** Resolve historical ownership and clock evidence. Never reassign to today's logged-in student. */
export interface ObservationAttribution {
  assessCapture(submission: CaptureSubmission, context: AttributionContext): Promise<unknown>;
  assessSessionEvent(submission: SessionEventSubmission, context: AttributionContext): Promise<unknown>;
}
export interface ModelCompatibility {
  assess(submission: ObservationSubmission): Promise<unknown>;
}

/**
 * All methods execute within the same serializable transaction. Production adapters must enforce
 * capture ID, observation ID, (capture ID, analysis revision), event/revision and session/sequence
 * uniqueness atomically, return detached records, and roll back every write on failure.
 */
export interface ObservationTransaction {
  getCapture(captureId: string): Promise<StoredCapture | null>;
  putCapture(capture: StoredCapture): Promise<void>;
  getObservation(observationId: string): Promise<ScopedObservation | null>;
  getObservationRevision(captureId: string, analysisRevision: number): Promise<ScopedObservation | null>;
  listCaptureObservations(captureId: string): Promise<readonly ScopedObservation[]>;
  putObservation(observation: ScopedObservation): Promise<void>;
  /** Reserve a duplicate delivery's new ID without creating another observation. */
  putObservationAlias(aliasId: string, canonicalObservationId: string): Promise<void>;
  getSessionEvent(eventId: string, eventRevision: number): Promise<RecordedSessionEvent | null>;
  listEventRevisions(eventId: string): Promise<readonly RecordedSessionEvent[]>;
  listSessionEvents(sessionId: string): Promise<readonly RecordedSessionEvent[]>;
  putSessionEvent(event: RecordedSessionEvent): Promise<void>;
}
export interface ObservationRepository {
  transaction<T>(operation: (transaction: ObservationTransaction) => Promise<T>): Promise<T>;
}
export interface ObservationIntakePorts {
  readonly clock: IntakeClock;
  readonly devices: DeviceAuthorization;
  readonly attribution: ObservationAttribution;
  readonly compatibility: ModelCompatibility;
  readonly repository: ObservationRepository;
}
export type IntakeFailure =
  | { readonly status: "rejected"; readonly reason: string; readonly issues?: readonly ServiceContractIssue[] }
  | { readonly status: "conflict"; readonly reason: "identity_conflict" | "content_conflict" | "sequence_conflict" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" };
export type IntakeResult<T> =
  | { readonly status: "accepted" | "duplicate"; readonly record: T }
  | IntakeFailure;

function scopeOf(value: ObservationScope): ObservationScope {
  return { facilityId: value.facilityId, studentId: value.studentId, deviceId: value.deviceId };
}
function isScope(value: unknown): value is ObservationScope {
  return isServiceRecord(value) && hasServiceKeys(value, ["facilityId", "studentId", "deviceId"])
    && [value.facilityId, value.studentId, value.deviceId].every(isServiceId);
}
function sameScope(a: ObservationScope, b: ObservationScope): boolean {
  return a.facilityId === b.facilityId && a.studentId === b.studentId && a.deviceId === b.deviceId;
}
function stable(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(stable).join(",")}]`;
  if (isServiceRecord(value)) return `{${Object.keys(value).sort().map((key) => `${JSON.stringify(key)}:${stable(value[key])}`).join(",")}}`;
  return JSON.stringify(value);
}
function immutable<T>(value: T): T {
  if (value !== null && typeof value === "object") {
    for (const child of Object.values(value)) immutable(child);
    Object.freeze(value);
  }
  return value;
}
function conflict(reason: "identity_conflict" | "content_conflict" | "sequence_conflict"): IntakeFailure {
  return { status: "conflict", reason };
}
function retryable(): IntakeFailure { return { status: "retryable_error", reason: "dependency_failure" }; }
function checkedCapture(value: unknown): StoredCapture {
  const result = validateStoredCapture(value);
  if (!result.ok) throw new Error("Invalid repository capture");
  return immutable(result.value);
}
function checkedObservation(value: unknown): ScopedObservation {
  if (!isServiceRecord(value) || !hasServiceKeys(value, ["scope", "revision", "captureLink", "captureReceivedAt"]) || !isScope(value.scope)
    || !["pending_capture", "linked", "scope_conflict"].includes(String(value.captureLink))
    || (value.captureLink === "linked" ? !isServiceInstant(value.captureReceivedAt) : value.captureReceivedAt !== null))
    throw new Error("Invalid repository observation");
  const result = validateObservationRevision(value.revision);
  if (!result.ok) throw new Error("Invalid repository revision");
  return immutable({ scope: scopeOf(value.scope), revision: result.value, captureLink: value.captureLink as ScopedObservation["captureLink"],
    captureReceivedAt: value.captureReceivedAt as string | null });
}
function checkedEvent(value: unknown): RecordedSessionEvent {
  const result = validateRecordedSessionEvent(value);
  if (!result.ok) throw new Error("Invalid repository event");
  return immutable(result.value);
}
function without(value: object, omitted: readonly string[]): Record<string, unknown> {
  return Object.fromEntries(Object.entries(value).filter(([key]) => !omitted.includes(key)));
}
function sessionPayload(value: RecordedSessionEvent): Record<string, unknown> {
  return without(value, ["receivedAt", "timeTrust"]);
}

/** Domain-only intake: no HTTP route, default persistence, auth provider or device registration. */
export class ObservationIntakeService {
  constructor(private readonly ports: ObservationIntakePorts) {}

  private async authorize(context: unknown, scope: ObservationScope, action: "study.write" | "observation.write", now: string)
    : Promise<{ accountId: string } | IntakeFailure> {
    const decision = authorizeServiceAccess(context, { action, facilityId: scope.facilityId, studentId: scope.studentId }, now);
    if (!decision.allowed) return { status: "rejected", reason: decision.reason };
    const request = immutable({ ...scopeOf(scope), accountId: decision.accountId, checkedAt: now });
    const device = await this.ports.devices.authorize(request);
    if (!isServiceRecord(device)) throw new Error("Invalid device authorization response");
    if ((device.status === "denied" || device.status === "unverified") && hasServiceKeys(device, ["status"]))
      return { status: "rejected", reason: device.status === "denied" ? "device_denied" : "device_unverified" };
    if (device.status !== "verified" || !hasServiceKeys(device, ["status", "binding"]) || !isServiceRecord(device.binding)
      || !hasServiceKeys(device.binding, ["facilityId", "studentId", "deviceId", "accountId", "checkedAt"])
      || ![device.binding.facilityId, device.binding.studentId, device.binding.deviceId, device.binding.accountId].every(isServiceId)
      || !isServiceInstant(device.binding.checkedAt)) throw new Error("Invalid device binding");
    if (stable(device.binding) !== stable(request)) return { status: "rejected", reason: "device_scope_mismatch" };
    return { accountId: decision.accountId };
  }

  async ingestCapture(input: unknown, context: unknown): Promise<IntakeResult<StoredCapture>> {
    const checked = validateCaptureSubmission(input);
    if (!checked.ok) return { status: "rejected", reason: "invalid_payload", issues: checked.issues };
    const submission = immutable(checked.value);
    const scope = scopeOf(submission);
    try {
      const now = this.ports.clock.now();
      if (!isServiceInstant(now)) return retryable();
      const authorized = await this.authorize(context, scope, "observation.write", now);
      if ("status" in authorized) return authorized;
      return await this.ports.repository.transaction(async (transaction) => {
        const previous = await transaction.getCapture(submission.captureId);
        if (previous !== null) {
          const existing = checkedCapture(previous);
          if (!sameScope(existing.submission, scope)) return conflict("identity_conflict");
          return stable(existing.submission) === stable(submission)
            ? { status: "duplicate" as const, record: existing } : conflict("content_conflict");
        }
        const attribution = await this.ports.attribution.assessCapture(submission, immutable({ accountId: authorized.accountId, receivedAt: now }));
        if (!isServiceRecord(attribution) || !hasServiceKeys(attribution, ["scope", "captureId", "capturedAt", "sessionId", "associationStatus", "assignmentRevision", "timeTrust"])
          || !isScope(attribution.scope)) throw new Error("Invalid capture attribution");
        if (!sameScope(attribution.scope, scope) || attribution.captureId !== submission.captureId
          || attribution.capturedAt !== submission.capturedAt || attribution.sessionId !== submission.sessionId)
          return conflict("identity_conflict");
        const record = checkedCapture({ submission, receivedAt: now, associationStatus: attribution.associationStatus,
          assignmentRevision: attribution.assignmentRevision, timeTrust: attribution.timeTrust });
        const pending = (await transaction.listCaptureObservations(submission.captureId)).map(checkedObservation);
        if (pending.some((observation) => !sameScope(observation.scope, scope))) {
          // Preserve original owner and receipt. No conflicting capture may claim these observations.
          for (const observation of pending) {
            if (!sameScope(observation.scope, scope))
              await transaction.putObservation(immutable({ ...observation, captureLink: "scope_conflict", captureReceivedAt: null }));
          }
          return conflict("identity_conflict");
        }
        await transaction.putCapture(record);
        for (const observation of pending) {
          // A prior ownership conflict remains quarantined; it is not silently repaired by a retry.
          if (observation.captureLink !== "scope_conflict")
            await transaction.putObservation(immutable({ ...observation, captureLink: "linked", captureReceivedAt: record.receivedAt }));
        }
        return { status: "accepted" as const, record };
      });
    } catch { return retryable(); }
  }

  async ingestObservation(input: unknown, context: unknown): Promise<IntakeResult<ScopedObservation>> {
    if (!isServiceRecord(input) || !hasServiceKeys(input, ["scope", "submission"]) || !isScope(input.scope))
      return { status: "rejected", reason: "invalid_payload" };
    const checked = validateObservationSubmission(input.submission);
    if (!checked.ok) return { status: "rejected", reason: "invalid_payload", issues: checked.issues };
    const submission = immutable(checked.value);
    const scope = immutable(scopeOf(input.scope));
    try {
      const now = this.ports.clock.now();
      if (!isServiceInstant(now)) return retryable();
      const authorized = await this.authorize(context, scope, "observation.write", now);
      if ("status" in authorized) return authorized;
      return await this.ports.repository.transaction(async (transaction) => {
        const byId = await transaction.getObservation(submission.observationId);
        const byRevision = await transaction.getObservationRevision(submission.captureId, submission.analysisRevision);
        if (byId !== null || byRevision !== null) {
          const existing = checkedObservation(byId ?? byRevision);
          if (!sameScope(existing.scope, scope)) return conflict("identity_conflict");
          const same = stable(without(existing.revision.submission, ["observationId"])) === stable(without(submission, ["observationId"]));
          if (!same) return conflict("content_conflict");
          if (byId === null) await transaction.putObservationAlias(submission.observationId, existing.revision.submission.observationId);
          return { status: "duplicate" as const, record: existing };
        }
        const captureInput = await transaction.getCapture(submission.captureId);
        const capture = captureInput === null ? null : checkedCapture(captureInput);
        if (capture !== null && !sameScope(capture.submission, scope)) return conflict("identity_conflict");
        const pending = (await transaction.listCaptureObservations(submission.captureId)).map(checkedObservation);
        if (pending.some((observation) => !sameScope(observation.scope, scope))) return conflict("identity_conflict");
        const assessed = await this.ports.compatibility.assess(submission);
        const compatibility = assessed === undefined ? "unverified" : assessed;
        if (compatibility !== "compatible" && compatibility !== "incompatible" && compatibility !== "unverified")
          throw new Error("Invalid compatibility response");
        const record = checkedObservation({ scope, revision: { submission, receivedAt: now, compatibility },
          captureLink: capture === null ? "pending_capture" : "linked", captureReceivedAt: capture?.receivedAt ?? null });
        await transaction.putObservation(record);
        return { status: "accepted" as const, record };
      });
    } catch { return retryable(); }
  }

  async ingestSessionEvent(input: unknown, context: unknown): Promise<IntakeResult<RecordedSessionEvent>> {
    const checked = validateSessionEventSubmission(input);
    if (!checked.ok) return { status: "rejected", reason: "invalid_payload", issues: checked.issues };
    const submission = immutable(checked.value);
    const scope = scopeOf(submission);
    try {
      const now = this.ports.clock.now();
      if (!isServiceInstant(now)) return retryable();
      const authorized = await this.authorize(context, scope, "study.write", now);
      if ("status" in authorized) return authorized;
      return await this.ports.repository.transaction(async (transaction) => {
        const previous = await transaction.getSessionEvent(submission.eventId, submission.eventRevision);
        if (previous !== null) {
          const existing = checkedEvent(previous);
          if (!sameScope(existing, scope)) return conflict("identity_conflict");
          return stable(sessionPayload(existing)) === stable(submission)
            ? { status: "duplicate" as const, record: existing } : conflict("content_conflict");
        }
        const revisions = (await transaction.listEventRevisions(submission.eventId)).map(checkedEvent);
        if (revisions.some((event) => !sameScope(event, scope) || event.sessionId !== submission.sessionId)) return conflict("identity_conflict");
        if (revisions.some((event) => event.sequence !== submission.sequence)) return conflict("sequence_conflict");
        const session = (await transaction.listSessionEvents(submission.sessionId)).map(checkedEvent);
        if (session.some((event) => !sameScope(event, scope))) return conflict("identity_conflict");
        if (session.some((event) => event.sequence === submission.sequence && event.eventId !== submission.eventId)) return conflict("sequence_conflict");
        const attribution = await this.ports.attribution.assessSessionEvent(submission, immutable({ accountId: authorized.accountId, receivedAt: now }));
        if (!isServiceRecord(attribution) || !hasServiceKeys(attribution, ["scope", "eventId", "sessionId", "occurredAt", "timeTrust"])
          || !isScope(attribution.scope)) throw new Error("Invalid session attribution");
        if (!sameScope(attribution.scope, scope) || attribution.eventId !== submission.eventId
          || attribution.sessionId !== submission.sessionId || attribution.occurredAt !== submission.occurredAt)
          return conflict("identity_conflict");
        const recorded = recordSessionEvent(submission, { receivedAt: now, timeTrust: attribution.timeTrust });
        if (!recorded.ok) throw new Error("Invalid session receipt");
        const record = immutable(recorded.value);
        await transaction.putSessionEvent(record);
        return { status: "accepted" as const, record };
      });
    } catch { return retryable(); }
  }
}

export interface ObservationSelectionOptions {
  readonly captureId: string;
  readonly dataCutoff: string;
  /** Explicit and recorded with the result; there is no implicit success-first fallback. */
  readonly compatibility: "compatible_only" | "all";
}
export type ObservationSelection =
  | { readonly status: "selected"; readonly record: ScopedObservation; readonly policy: ObservationSelectionOptions }
  | { readonly status: "unavailable"; readonly reason: "no_eligible_revision"; readonly policy: ObservationSelectionOptions }
  | { readonly status: "unresolved"; readonly reason: "invalid_input" | "conflicting_revision" | "identity_conflict" };

/** Highest eligible revision at the fixed receipt cutoff, including failed/skipped revisions. */
export function selectObservationRevision(recordsInput: unknown, optionsInput: unknown): ObservationSelection {
  if (!Array.isArray(recordsInput) || !isServiceRecord(optionsInput)
    || !hasServiceKeys(optionsInput, ["captureId", "dataCutoff", "compatibility"])
    || !isServiceId(optionsInput.captureId) || !isServiceInstant(optionsInput.dataCutoff)
    || (optionsInput.compatibility !== "compatible_only" && optionsInput.compatibility !== "all"))
    return { status: "unresolved", reason: "invalid_input" };
  const policy: ObservationSelectionOptions = immutable({ captureId: optionsInput.captureId,
    dataCutoff: optionsInput.dataCutoff, compatibility: optionsInput.compatibility });
  try {
    // Apply the receipt cutoff before merging histories or detecting their conflicts. A later
    // delivery must not enrich or invalidate an earlier view, even for the same revision.
    const records = recordsInput.map(checkedObservation).filter((record) => record.revision.submission.captureId === policy.captureId
      && record.revision.receivedAt <= policy.dataCutoff);
    if (records.some((record) => record.captureLink === "scope_conflict")
      || records.some((record) => !sameScope(record.scope, records[0]!.scope)))
      return { status: "unresolved", reason: "identity_conflict" };
    const byRevision = new Map<number, ScopedObservation>();
    for (const record of records) {
      const revision = record.revision.submission.analysisRevision;
      const previous = byRevision.get(revision);
      if (previous && (stable(previous.revision.submission) !== stable(record.revision.submission)
        || previous.revision.compatibility !== record.revision.compatibility))
        return { status: "unresolved", reason: "conflicting_revision" };
      if (!previous) {
        byRevision.set(revision, record);
        continue;
      }
      if (previous.captureLink === "linked" && record.captureLink === "linked"
        && previous.captureReceivedAt !== record.captureReceivedAt)
        return { status: "unresolved", reason: "conflicting_revision" };
      // Link enrichment may follow the original pending record. Keep both independent first
      // receipts: choosing a single snapshot would either lose the link or replace receivedAt.
      const linked = previous.captureLink === "linked" ? previous : record.captureLink === "linked" ? record : null;
      byRevision.set(revision, immutable({ scope: previous.scope,
        revision: { ...previous.revision, receivedAt: previous.revision.receivedAt < record.revision.receivedAt
          ? previous.revision.receivedAt : record.revision.receivedAt },
        captureLink: linked === null ? "pending_capture" : "linked", captureReceivedAt: linked?.captureReceivedAt ?? null }));
    }
    const selected = [...byRevision.values()].filter((record) => record.captureLink === "linked" && record.captureReceivedAt! <= policy.dataCutoff
      && (policy.compatibility === "all" || record.revision.compatibility === "compatible"))
      .sort((a, b) => b.revision.submission.analysisRevision - a.revision.submission.analysisRevision)[0];
    return selected ? { status: "selected", record: selected, policy }
      : { status: "unavailable", reason: "no_eligible_revision", policy };
  } catch { return { status: "unresolved", reason: "invalid_input" }; }
}
