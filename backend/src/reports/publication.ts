import {
  isServiceId, isServiceInstant, isServiceRecord, replayStudySession,
  type EvidencePointer, type FacilityReportRevision,
  type StudentReportDocument, type StudyPeriod,
} from "@runners-high/contracts";
import { aggregateFacility } from "../aggregation/aggregate.js";
import { canonical, manifestHash, prepareStudent } from "../aggregation/preparation.js";
import { validateAggregationInput } from "../aggregation/validation.js";
import type { AggregationInput, AggregationPolicy, FacilityAggregate } from "../aggregation/types.js";
import { renderStudentReport, reportTemplateVersion } from "./render.js";
import { planReportTrigger, type ReportPublicationSlot, type ReportSchedule } from "./schedule.js";

/** Explicit limits only. This policy is not an operating default or a retention policy. */
export interface ReportEvidencePolicy {
  readonly version: string;
  readonly strategy: "finding_order_round_robin";
  readonly maxPerStudent: number;
  readonly maxPerReport: number;
  readonly maxBytesPerReport: number;
  readonly maxBytesPerImage: number;
  readonly metadataTimeoutMs: number;
  readonly dispatchTimeoutMs: number;
}
export interface ReportEvidenceCandidate extends EvidencePointer {
  readonly facilityId: string;
  readonly studentId: string;
  /** The exact eligible capture supporting the referenced finding/episode, not an image-ID lookup. */
  readonly captureId: string;
  readonly deviceId: string;
  readonly capturedAt: string;
  readonly findingIds: readonly string[];
  readonly episodeIds: readonly string[];
}
export interface ReportEvidenceMetadata extends EvidencePointer {
  readonly facilityId: string;
  readonly studentId: string;
  readonly captureId: string;
  readonly deviceId: string;
  readonly byteSize: number;
  readonly mimeType: "image/jpeg" | "image/png" | "image/webp";
}
export interface ReportEvidenceIntent extends ReportEvidenceMetadata {
  readonly intentId: string;
  readonly facilityId: string;
  readonly serviceDate: string;
  readonly facilityReportId: string;
  readonly facilityRevision: number;
  readonly reportId: string;
  readonly reportRevision: number;
  readonly purpose: "report_evidence";
  readonly findingIds: readonly string[];
  readonly episodeIds: readonly string[];
  readonly selectedAt: string;
  readonly capturedAt: string;
  readonly policyVersion: string;
}
export interface SavedReportEvidenceCandidate extends ReportEvidenceCandidate {
  readonly reportId: string;
  readonly reportRevision: number;
}
/** Durable pending metadata work. The original report scope, identity and budget never change. */
export interface ReportEvidenceSelectionState {
  readonly work: {
    readonly workId: string;
    readonly facilityId: string;
    readonly serviceDate: string;
    readonly facilityReportId: string;
    readonly facilityRevision: number;
    readonly selectedAt: string;
    readonly policy: ReportEvidencePolicy;
    readonly candidates: readonly SavedReportEvidenceCandidate[];
  };
  readonly resolutions: readonly {
    readonly candidateKey: string;
    readonly status: "pending_metadata" | "selected" | "selection_limit";
    readonly metadata: ReportEvidenceMetadata | null;
    readonly intentId: string | null;
  }[];
}
export interface ReportEvidenceSelection {
  readonly studentId: string;
  readonly reportId: string;
  readonly revision: number;
  readonly status: "unconfigured" | "prepared" | "metadata_unavailable";
  readonly intentIds: readonly string[];
  readonly issues: readonly { readonly evidenceId: string; readonly reason: string }[];
}
type AvailableAggregate = Extract<FacilityAggregate, { status: "available" }>;
export interface PublishedReportBundle {
  readonly facility: FacilityReportRevision;
  readonly reports: readonly StudentReportDocument[];
  readonly counts: AvailableAggregate["counts"];
  readonly metadata: {
    readonly publicationKind: "first" | "delayed_first" | "supplement";
    readonly scheduledAt: string;
    readonly generatedAt: string;
    readonly inputSemanticHash: string;
    readonly policyHash: string;
    /** Exact rendering/aggregation context, including periodMinutes. */
    readonly aggregationPolicy: AggregationPolicy;
    readonly evidencePolicy: ReportEvidencePolicy | null;
    readonly supersedes: { readonly facilityReportId: string; readonly revision: number } | null;
  };
  /** Immutable selection record; never claims that a photo has been acquired. */
  readonly evidenceSelections: readonly ReportEvidenceSelection[];
}
export interface PublicationReadRepository {
  getLatest(facilityId: string, serviceDate: string): Promise<PublishedReportBundle | null>;
  getRevision(facilityId: string, serviceDate: string, revision: number): Promise<PublishedReportBundle | null>;
}
export interface PublicationSlotRecord {
  readonly slot: ReportPublicationSlot;
  readonly outcome: "published" | "unchanged";
  readonly inputSemanticHash: string;
  readonly policyHash: string;
  readonly facilityRevision: number;
  readonly evaluatedAt: string;
  readonly dataCutoff: string;
}
export interface PublicationTransaction {
  getLatest(): Promise<PublishedReportBundle | null>;
  getSlot(slot: ReportPublicationSlot): Promise<PublicationSlotRecord | null>;
  getRevision(revision: number): Promise<PublishedReportBundle | null>;
  /** Bundle, student documents, intents and slot result are committed together or all rolled back. */
  putBundle(bundle: PublishedReportBundle, intents: readonly ReportEvidenceIntent[]): Promise<void>;
  putSlot(record: PublicationSlotRecord): Promise<void>;
  getEvidenceSelection(workId: string): Promise<ReportEvidenceSelectionState | null>;
  putEvidenceSelection(state: ReportEvidenceSelectionState): Promise<void>;
  putEvidenceIntent(intent: ReportEvidenceIntent): Promise<void>;
}
export interface EvidenceDispatchRecord {
  readonly intentId: string;
  readonly attemptedAt: string;
  readonly status: "request_registered" | "pending" | "unavailable";
  readonly requestId: string | null;
}
/** Real adapters must serialize the facility/day and enforce append-only revision/slot uniqueness. */
export interface ReportPublicationRepository extends PublicationReadRepository {
  transaction<T>(facilityId: string, serviceDate: string, operation: (transaction: PublicationTransaction) => Promise<T>): Promise<T>;
  listPendingEvidence(facilityId: string, serviceDate: string): Promise<readonly ReportEvidenceIntent[]>;
  listPendingEvidenceSelections(facilityId: string, serviceDate: string): Promise<readonly ReportEvidenceSelectionState[]>;
  recordEvidenceDispatch(records: readonly EvidenceDispatchRecord[]): Promise<void>;
}
export interface ReportPublicationPorts {
  readonly clock: { now(): string };
  /** Must read one consistent authoritative snapshot at the requested immutable receipt cutoff. */
  readonly input: { read(request: { readonly period: StudyPeriod; readonly dataCutoff: string }): Promise<unknown> };
  readonly repository: ReportPublicationRepository;
  readonly evidence: {
    resolveMetadata(candidates: readonly ReportEvidenceCandidate[], signal: AbortSignal): Promise<unknown>;
    /** Idempotent by intentId. An accepted request is not an acquired image. */
    dispatch(intents: readonly ReportEvidenceIntent[], signal: AbortSignal): Promise<unknown>;
  };
}
export type ReportPublicationResult = (
  | { readonly status: "published" | "duplicate" | "unchanged" | "slot_locked"; readonly bundle: PublishedReportBundle }
  | { readonly status: "not_due"; readonly scheduledAt: string }
  | { readonly status: "invalid_configuration"; readonly reason: string }
  | { readonly status: "invalid_input"; readonly issues: readonly string[] }
  | { readonly status: "roster_unavailable"; readonly reason: string }
  | { readonly status: "policy_change_requires_command" }
  | { readonly status: "retryable_error"; readonly reason: "read_failed" | "repository_failed" }
) & { readonly recoveredFirst?: PublishedReportBundle };
interface PreparedPublication {
  readonly input: AggregationInput;
  readonly aggregate: AvailableAggregate;
  readonly inputSemanticHash: string;
  readonly policyHash: string;
  readonly rendered: ReadonlyMap<string, ReturnType<typeof renderStudentReport>>;
}
const copy = <T>(value: T): T => structuredClone(value);
const scopeKey = (facilityId: string, serviceDate: string) => [facilityId, serviceDate];
const reportId = (facilityId: string, serviceDate: string, studentId?: string) =>
  `${studentId === undefined ? "facility-report" : "student-report"}-${manifestHash([...scopeKey(facilityId, serviceDate), studentId ?? null])}`;
const evidenceKey = (value: { studentId: string; evidenceId: string; contentHash: string }) =>
  canonical([value.studentId, value.evidenceId, value.contentHash]);
const sortedUnique = (values: readonly string[]) => [...new Set(values)].sort();
const isCount = (value: unknown): value is number => typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
const isPositive = (value: unknown): value is number => isCount(value) && value > 0;
function isEvidencePolicy(value: ReportEvidencePolicy | null): boolean {
  return value === null || isServiceRecord(value) && typeof value.version === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value.version)
    && value.strategy === "finding_order_round_robin"
    && [value.maxPerStudent, value.maxPerReport, value.maxBytesPerReport, value.maxBytesPerImage].every(isCount)
    && [value.metadataTimeoutMs, value.dispatchTimeoutMs].every(isPositive)
    && value.metadataTimeoutMs <= 2_147_483_647 && value.dispatchTimeoutMs <= 2_147_483_647;
}
async function bounded<T>(milliseconds: number, operation: (signal: AbortSignal) => Promise<T>): Promise<T> {
  const controller = new AbortController(); let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<never>((_, reject) => {
    timer = setTimeout(() => { controller.abort(); reject(new Error("evidence_timeout")); }, milliseconds);
  });
  try { return await Promise.race([Promise.resolve().then(() => operation(controller.signal)), timeout]); }
  finally { if (timer !== undefined) clearTimeout(timer); }
}

/**
 * Compare meaningful analysis inputs, not cutoff/receipt counters or the raw aggregate manifest.
 * Keep every variant of any target capture ID so an out-of-window/scope conflict cannot disappear.
 */
function semanticHash(input: AggregationInput, aggregate: AvailableAggregate): string {
  const targetIds = new Set(input.captures.filter((capture) => capture.submission.capturePurpose === "study_analysis"
    && capture.submission.analysisEligibility === "eligible").map((capture) => capture.submission.captureId));
  const selectedInput: AggregationInput = { ...input, captures: input.captures.filter((capture) => targetIds.has(capture.submission.captureId)),
    observations: input.observations.filter((observation) => targetIds.has(observation.revision.submission.captureId)) };
  const students = aggregate.roster.status === "ready" ? aggregate.roster.students : [];
  const projected = students.map(({ studentId }) => {
    try {
      const prepared = prepareStudent(selectedInput, studentId);
      const sessionIds = new Set(prepared.rows.flatMap((row) => row.capture?.submission.sessionId ? [row.capture.submission.sessionId] : []));
      const ownEvents = selectedInput.sessions.events.filter((event) => event.studentId === studentId && event.facilityId === input.period.facilityId);
      const sessions = sortedUnique(ownEvents.map((event) => event.sessionId)).flatMap((sessionId) => {
        const replay = replayStudySession(selectedInput.sessions.events, { sessionId, dataCutoff: input.dataCutoff });
        const touchesDay = replay.intervals.some((interval) => interval.start < input.period.end
          && (interval.end === null || interval.end > input.period.start));
        if (!touchesDay && !sessionIds.has(sessionId) && !ownEvents.some((event) => event.sessionId === sessionId
          && event.occurredAt >= input.period.start && event.occurredAt < input.period.end)) return [];
        return [{ sessionId, status: replay.status, endStatus: replay.endStatus, intervals: replay.intervals,
          selectedEvents: replay.selectedEvents.map((event) => ({ ...event, receivedAt: null })) }];
      });
      return { studentId, sessionState: prepared.sessionState, limitations: prepared.limitations,
        expectedObservations: prepared.expectedObservations, expectedSlotIdsInWindow: prepared.expectedSlotIdsInWindow,
        samplingPolicyVersions: prepared.samplingPolicyVersions, sessions,
        rows: prepared.rows.map((row) => ({ ...row,
          capture: row.capture === null ? null : { ...row.capture, receivedAt: null },
          revision: row.revision === null ? null : { ...row.revision, receivedAt: null },
        })) };
    } catch { return { studentId, status: "processing_failed" }; }
  }).sort((a, b) => a.studentId.localeCompare(b.studentId));
  return manifestHash({ period: input.period,
    roster: aggregate.roster.status === "ready" ? { rosterVersion: aggregate.roster.rosterVersion,
      students: [...aggregate.roster.students].sort((a, b) => a.studentId.localeCompare(b.studentId))
        .map((student) => ({ ...student, teacherAccountIds: sortedUnique(student.teacherAccountIds) })) } : null,
    students: projected });
}

async function preparePublication(ports: ReportPublicationPorts, schedule: ReportSchedule, slot: ReportPublicationSlot,
  evidencePolicy: ReportEvidencePolicy | null, now: string): Promise<PreparedPublication | ReportPublicationResult> {
  const plan = planReportTrigger(schedule, slot, now);
  if (plan.status !== "due") return plan;
  let raw: unknown;
  try { raw = await ports.input.read({ period: copy(plan.period), dataCutoff: plan.dataCutoff }); }
  catch { return { status: "retryable_error", reason: "read_failed" }; }
  const checked = validateAggregationInput(raw);
  if (!checked.ok) return { status: "invalid_input", issues: checked.issues };
  const input = copy(checked.value);
  if (input.dataCutoff !== plan.dataCutoff || canonical(input.period) !== canonical(plan.period)
    || input.policy.scope !== "day" || input.window.start !== plan.period.start || input.window.end !== plan.period.end)
    return { status: "invalid_input", issues: ["publication_snapshot_scope"] };
  const aggregate = aggregateFacility(input);
  if (aggregate.status === "invalid_input") return aggregate;
  if (aggregate.status === "roster_unavailable") return { status: "roster_unavailable",
    reason: aggregate.roster.status === "unavailable" ? aggregate.roster.reason : "not_loaded" };
  const rendered = new Map<string, ReturnType<typeof renderStudentReport>>();
  try {
    for (const student of aggregate.students) if (student.status === "available")
      rendered.set(student.studentId, renderStudentReport(student.aggregate, { periodMinutes: input.policy.periodMinutes }));
  } catch { return { status: "invalid_input", issues: ["report_render_context"] }; }
  return { input, aggregate, rendered, inputSemanticHash: semanticHash(input, aggregate),
    policyHash: manifestHash({ period: input.period, firstDataCutoff: schedule.firstDataCutoff,
      supplementDataCutoff: schedule.supplementDataCutoff, aggregationPolicy: input.policy, evidencePolicy, templateVersion: reportTemplateVersion }) };
}

interface EvidenceSelectionIssue {
  readonly studentId: string;
  readonly evidenceId: string;
  readonly contentHash: string;
  readonly reason: string;
}
function candidates(prepared: PreparedPublication): {
  readonly requested: readonly ReportEvidenceCandidate[]; readonly issues: readonly EvidenceSelectionIssue[];
} {
  const issues: EvidenceSelectionIssue[] = [];
  const perStudent = [...prepared.rendered.entries()].sort(([a], [b]) => a.localeCompare(b)).map(([studentId, content]) => {
    const student = prepared.aggregate.students.find((item) => item.studentId === studentId);
    if (student?.status !== "available") return [];
    const aggregate = student.aggregate;
    const refs: EvidencePointer[] = [...content.findings.flatMap((finding) =>
      aggregate.findings.find((item) => item.findingId === finding.findingId)?.evidenceRefs ?? []), ...content.evidenceRefs];
    // Preparation owns receipt cutoffs, immutable-ID conflicts, session scope and exclusions.
    // The selected manifest alone is insufficient: it also retains excluded observations.
    const rows = prepareStudent(prepared.input, studentId).rows.filter((row) => row.inWindow && row.withinDay
      && row.targetEligible && row.status === "eligible" && row.capture !== null && row.factors !== null
      && row.hasReceivedObservation && row.revision?.compatibility === "compatible"
      && row.revision.submission.inferenceStatus === "success");
    const seen = new Set<string>();
    return refs.flatMap((ref) => {
      const key = canonical([ref.evidenceId, ref.contentHash]); if (seen.has(key)) return []; seen.add(key);
      const matches = (value: EvidencePointer) => value.evidenceId === ref.evidenceId && value.contentHash === ref.contentHash;
      const supporting = rows.flatMap((row) => {
        const capture = row.capture!.submission;
        if (!capture.imageRef || !matches(capture.imageRef)) return [];
        const episodeIds = sortedUnique(aggregate.facts.episodes.filter((episode) => episode.captureIds.includes(capture.captureId)
          && episode.evidenceRefs.some(matches)).map((episode) => episode.episodeId));
        // These are the positive rows supplying stable_study_observation evidence in metrics.ts.
        // Never infer support merely from sharing an image with a different valid observation.
        const stablePositive = !row.authorizedPhoneStudy && row.factors!.person_visible === "yes"
          && row.factors!.reading_or_writing === "yes" && row.factors!.phone_interaction === "no"
          && row.factors!.desk_resting === "no";
        const findingIds = sortedUnique(aggregate.findings.filter((finding) => finding.evidenceRefs.some(matches)
          && (finding.kind === "stable_study_observation" ? stablePositive
            : finding.episodeIds.some((episodeId) => episodeIds.includes(episodeId)))).map((finding) => finding.findingId));
        return episodeIds.length === 0 && findingIds.length === 0 ? [] : [{ ...ref,
          facilityId: prepared.input.period.facilityId, studentId, captureId: capture.captureId,
          deviceId: capture.deviceId, capturedAt: capture.capturedAt, findingIds, episodeIds }];
      }).sort((a, b) => a.capturedAt.localeCompare(b.capturedAt) || a.captureId.localeCompare(b.captureId));
      // One immutable image is requested once. Only the chosen capture's actual source links are attached.
      const selected = supporting[0];
      if (selected) return [selected];
      issues.push({ studentId, ...ref, reason: "source_capture_unresolved" });
      return [];
    });
  });
  const result: ReportEvidenceCandidate[] = [];
  for (let round = 0; perStudent.some((values) => values.length > round); round++)
    for (const values of perStudent) if (values[round]) result.push(values[round]!);
  return { requested: result, issues };
}
interface PreparedEvidence {
  readonly requested: readonly ReportEvidenceCandidate[];
  readonly selected: readonly { readonly candidate: ReportEvidenceCandidate; readonly metadata: ReportEvidenceMetadata }[];
  readonly issues: readonly EvidenceSelectionIssue[];
}

function savedCandidates(requested: readonly ReportEvidenceCandidate[], reports: readonly StudentReportDocument[]): SavedReportEvidenceCandidate[] {
  return requested.map((candidate) => {
    const report = reports.find((value) => value.facts.studentId === candidate.studentId)!;
    return { ...candidate, reportId: report.reportId, reportRevision: report.revision };
  });
}
function intentFor(candidate: SavedReportEvidenceCandidate, metadata: ReportEvidenceMetadata,
  work: ReportEvidenceSelectionState["work"]): ReportEvidenceIntent {
  return { ...metadata,
    intentId: `report-evidence-${manifestHash([candidate.reportId, candidate.reportRevision, evidenceKey(candidate), work.policy.version])}`,
    facilityId: work.facilityId, serviceDate: work.serviceDate, facilityReportId: work.facilityReportId, facilityRevision: work.facilityRevision,
    reportId: candidate.reportId, reportRevision: candidate.reportRevision, purpose: "report_evidence",
    findingIds: candidate.findingIds, episodeIds: candidate.episodeIds, selectedAt: work.selectedAt,
    capturedAt: candidate.capturedAt, policyVersion: work.policy.version };
}
function resolvedMetadata(candidate: ReportEvidenceCandidate, response: unknown): ReportEvidenceMetadata | null {
  const entries = Array.isArray(response) ? response.filter((entry) => isServiceRecord(entry)
    && entry.facilityId === candidate.facilityId && entry.studentId === candidate.studentId
    && entry.evidenceId === candidate.evidenceId && entry.contentHash === candidate.contentHash) : [];
  const entry = entries[0];
  if (!isServiceRecord(entry) || entry.captureId !== candidate.captureId || entry.deviceId !== candidate.deviceId
    || !isPositive(entry.byteSize) || !["image/jpeg", "image/png", "image/webp"].includes(entry.mimeType as string)
    || entries.some((other) => canonical(other) !== canonical(entry))) return null;
  return { facilityId: candidate.facilityId, studentId: candidate.studentId, evidenceId: candidate.evidenceId, contentHash: candidate.contentHash,
    captureId: candidate.captureId, deviceId: candidate.deviceId, byteSize: entry.byteSize,
    mimeType: entry.mimeType as ReportEvidenceMetadata["mimeType"] };
}
async function completePendingSelection(ports: ReportPublicationPorts, state: ReportEvidenceSelectionState): Promise<void> {
  const pending = new Set(state.resolutions.filter((entry) => entry.status === "pending_metadata").map((entry) => entry.candidateKey));
  const requested = state.work.candidates.filter((candidate) => pending.has(evidenceKey(candidate)));
  if (requested.length === 0) return;
  let response: unknown;
  try { response = await bounded(state.work.policy.metadataTimeoutMs, (signal) => ports.evidence.resolveMetadata(copy(requested), signal)); }
  catch { return; }
  await ports.repository.transaction(state.work.facilityId, state.work.serviceDate, async (transaction) => {
    const current = await transaction.getEvidenceSelection(state.work.workId);
    if (!current || canonical(current.work) !== canonical(state.work)) throw new Error("evidence_selection_identity_conflict");
    const selected = current.resolutions.filter((entry) => entry.status === "selected");
    let selectedCount = selected.length; let totalBytes = selected.reduce((sum, entry) => sum + (entry.metadata?.byteSize ?? 0), 0);
    const perStudent = new Map<string, number>();
    for (const entry of selected) if (entry.metadata) perStudent.set(entry.metadata.studentId, (perStudent.get(entry.metadata.studentId) ?? 0) + 1);
    const resolutions = [...current.resolutions]; const policy = current.work.policy;
    for (const candidate of current.work.candidates) {
      const index = resolutions.findIndex((entry) => entry.candidateKey === evidenceKey(candidate));
      const entry = resolutions[index]; if (!entry || entry.status !== "pending_metadata") continue;
      const metadata = resolvedMetadata(candidate, response);
      if (selectedCount >= policy.maxPerReport || (perStudent.get(candidate.studentId) ?? 0) >= policy.maxPerStudent
        || metadata && (metadata.byteSize > policy.maxBytesPerImage || metadata.byteSize > policy.maxBytesPerReport - totalBytes)) {
        resolutions[index] = { ...entry, status: "selection_limit" }; continue;
      }
      if (metadata === null) continue;
      const intent = intentFor(candidate, metadata, current.work);
      await transaction.putEvidenceIntent(intent);
      resolutions[index] = { ...entry, status: "selected", metadata, intentId: intent.intentId };
      selectedCount++; totalBytes += metadata.byteSize;
      perStudent.set(candidate.studentId, (perStudent.get(candidate.studentId) ?? 0) + 1);
    }
    if (canonical(resolutions) !== canonical(current.resolutions)) await transaction.putEvidenceSelection({ work: current.work, resolutions });
  });
}
async function prepareEvidence(ports: ReportPublicationPorts, prepared: PreparedPublication,
  policy: ReportEvidencePolicy | null): Promise<PreparedEvidence> {
  if (policy === null) return { requested: [], selected: [], issues: [] };
  const binding = candidates(prepared); const { requested } = binding;
  if (requested.length === 0) return { requested, selected: [], issues: binding.issues };
  let response: unknown;
  try { response = await bounded(policy.metadataTimeoutMs, (signal) => ports.evidence.resolveMetadata(copy(requested), signal)); }
  catch { response = null; }
  const selected: { candidate: ReportEvidenceCandidate; metadata: ReportEvidenceMetadata }[] = [];
  const issues: EvidenceSelectionIssue[] = [...binding.issues];
  let totalBytes = 0; const perStudent = new Map<string, number>();
  for (const candidate of requested) {
    const metadata = resolvedMetadata(candidate, response);
    let reason: string | null = null;
    if (metadata === null) reason = "metadata_unavailable";
    else if (metadata.byteSize > policy.maxBytesPerImage || metadata.byteSize > policy.maxBytesPerReport - totalBytes
      || selected.length >= policy.maxPerReport || (perStudent.get(candidate.studentId) ?? 0) >= policy.maxPerStudent) reason = "selection_limit";
    if (reason !== null) { issues.push({ studentId: candidate.studentId, evidenceId: candidate.evidenceId, contentHash: candidate.contentHash, reason }); continue; }
    selected.push({ candidate, metadata: metadata! });
    totalBytes += metadata!.byteSize; perStudent.set(candidate.studentId, (perStudent.get(candidate.studentId) ?? 0) + 1);
  }
  return { requested, selected, issues };
}

/** Retryable outbox boundary. Failure/offline leaves pending intents; neither result means image acquisition. */
export async function dispatchPendingReportEvidence(ports: ReportPublicationPorts, facilityId: string, serviceDate: string,
  timeoutMs: number, resolvePendingMetadata = true): Promise<{ readonly status: "attempted" | "pending"; readonly attempted: number }> {
  if (!isPositive(timeoutMs) || timeoutMs > 2_147_483_647) return { status: "pending", attempted: 0 };
  if (resolvePendingMetadata) {
    try {
      const states = await ports.repository.listPendingEvidenceSelections(facilityId, serviceDate);
      for (const state of states) if (state.work.facilityId === facilityId && state.work.serviceDate === serviceDate)
        await completePendingSelection(ports, state);
    } catch { /* Unresolved work stays durable; already prepared intents can still be dispatched. */ }
  }
  let intents: readonly ReportEvidenceIntent[];
  try { intents = await ports.repository.listPendingEvidence(facilityId, serviceDate); }
  catch { return { status: "pending", attempted: 0 }; }
  if (intents.some((intent) => intent.facilityId !== facilityId || intent.serviceDate !== serviceDate)) return { status: "pending", attempted: 0 };
  if (intents.length === 0) return { status: "attempted", attempted: 0 };
  let attemptedAt: string;
  try { attemptedAt = ports.clock.now(); } catch { return { status: "pending", attempted: 0 }; }
  if (!isServiceInstant(attemptedAt)) return { status: "pending", attempted: 0 };
  let response: unknown;
  try { response = await bounded(timeoutMs, (signal) => ports.evidence.dispatch(copy(intents), signal)); }
  catch { response = null; }
  const records: EvidenceDispatchRecord[] = intents.map((intent) => {
    const values = Array.isArray(response) ? response.filter((value) => isServiceRecord(value) && value.intentId === intent.intentId) : [];
    const value = values[0];
    if (values.length === 1 && isServiceRecord(value) && value.status === "request_registered" && isServiceId(value.requestId))
      return { intentId: intent.intentId, attemptedAt, status: "request_registered", requestId: value.requestId };
    if (values.length === 1 && isServiceRecord(value) && value.status === "unavailable")
      return { intentId: intent.intentId, attemptedAt, status: "unavailable", requestId: null };
    return { intentId: intent.intentId, attemptedAt, status: "pending", requestId: null };
  });
  try { await ports.repository.recordEvidenceDispatch(records); }
  catch { return { status: "pending", attempted: intents.length }; }
  return { status: "attempted", attempted: intents.length };
}

async function publishSlot(ports: ReportPublicationPorts, schedule: ReportSchedule, slot: ReportPublicationSlot,
  evidencePolicy: ReportEvidencePolicy | null, triggeredAt: string): Promise<ReportPublicationResult> {
  const plan = planReportTrigger(schedule, slot, triggeredAt); if (plan.status !== "due") return plan;
  const prepared = await preparePublication(ports, schedule, slot, evidencePolicy, triggeredAt);
  if ("status" in prepared) return prepared;
  const preparedEvidence = await prepareEvidence(ports, prepared, evidencePolicy);
  let result: ReportPublicationResult;
  try {
    result = await ports.repository.transaction(plan.period.facilityId, plan.period.serviceDate, async (transaction): Promise<ReportPublicationResult> => {
      const latest = await transaction.getLatest(); const completed = await transaction.getSlot(slot);
      if (latest && latest.metadata.policyHash !== prepared.policyHash) return { status: "policy_change_requires_command" };
      if (completed) {
        const bundle = await transaction.getRevision(completed.facilityRevision);
        if (!bundle) throw new Error("missing_committed_revision");
        return { status: completed.inputSemanticHash === prepared.inputSemanticHash
          ? completed.outcome === "unchanged" ? "unchanged" : "duplicate" : "slot_locked", bundle };
      }
      if (slot === "supplement_02" && latest === null) throw new Error("first_publication_missing");
      const publishedAt = ports.clock.now();
      if (!isServiceInstant(publishedAt) || publishedAt < triggeredAt) throw new Error("invalid_publication_clock");
      if (slot === "supplement_02" && latest?.metadata.inputSemanticHash === prepared.inputSemanticHash) {
        await transaction.putSlot({ slot, outcome: "unchanged", inputSemanticHash: prepared.inputSemanticHash,
          policyHash: prepared.policyHash, facilityRevision: latest.facility.revision, evaluatedAt: publishedAt, dataCutoff: plan.dataCutoff });
        return { status: "unchanged", bundle: latest };
      }
      const revision = (latest?.facility.revision ?? 0) + 1;
      const facilityReportId = reportId(plan.period.facilityId, plan.period.serviceDate);
      const reports: StudentReportDocument[] = prepared.aggregate.students.flatMap((student) => {
        if (student.status !== "available") return [];
        const previous = latest?.reports.find((report) => report.facts.studentId === student.studentId);
        const content = prepared.rendered.get(student.studentId)!;
        return [{ reportId: reportId(plan.period.facilityId, plan.period.serviceDate, student.studentId), revision: (previous?.revision ?? 0) + 1,
          facts: student.aggregate.facts, generatedAt: publishedAt, publishedAt,
          ruleVersion: prepared.input.policy.attention?.version ?? null, templateVersion: content.templateVersion,
          supersedes: previous ? { reportId: previous.reportId, revision: previous.revision } : null,
          findings: content.findings, summary: content.summary, evidenceRefs: content.evidenceRefs, content }];
      });
      const work: ReportEvidenceSelectionState["work"] | null = evidencePolicy === null ? null : {
        workId: `report-selection-${manifestHash([facilityReportId, revision, evidencePolicy.version])}`,
        facilityId: plan.period.facilityId, serviceDate: plan.period.serviceDate, facilityReportId, facilityRevision: revision,
        selectedAt: publishedAt, policy: evidencePolicy, candidates: savedCandidates(preparedEvidence.requested, reports),
      };
      const intents: ReportEvidenceIntent[] = work === null ? [] : preparedEvidence.selected.map(({ candidate, metadata }) =>
        intentFor(work.candidates.find((saved) => evidenceKey(saved) === evidenceKey(candidate))!, metadata, work));
      const selectionState: ReportEvidenceSelectionState | null = work === null ? null : { work, resolutions: work.candidates.map((candidate) => {
        const chosen = preparedEvidence.selected.find((entry) => evidenceKey(entry.candidate) === evidenceKey(candidate));
        const intent = intents.find((entry) => evidenceKey(entry) === evidenceKey(candidate));
        const issue = preparedEvidence.issues.find((entry) => evidenceKey(entry) === evidenceKey(candidate));
        return { candidateKey: evidenceKey(candidate), status: chosen ? "selected" : issue?.reason === "selection_limit" ? "selection_limit" : "pending_metadata",
          metadata: chosen?.metadata ?? null, intentId: intent?.intentId ?? null };
      }) };
      const bundle: PublishedReportBundle = {
        facility: { facilityReportId, revision, roster: prepared.aggregate.roster, publicationSlot: slot,
          publicationState: prepared.aggregate.counts.processingFailedStudents > 0 || prepared.aggregate.counts.limitedStudents > 0 ? "limited" : "published",
          dataCutoff: plan.dataCutoff, publishedAt,
          students: prepared.aggregate.students.map((student) => {
            if (student.status === "failed") return { status: "failed", studentId: student.studentId, reason: "processing_failed" };
            const report = reports.find((value) => value.facts.studentId === student.studentId)!;
            return { status: "available", studentId: student.studentId, reportId: report.reportId, revision: report.revision };
          }) },
        reports, counts: prepared.aggregate.counts,
        metadata: { publicationKind: slot === "supplement_02" ? "supplement" : triggeredAt > plan.scheduledAt ? "delayed_first" : "first",
          scheduledAt: plan.scheduledAt, generatedAt: publishedAt, inputSemanticHash: prepared.inputSemanticHash, policyHash: prepared.policyHash,
          aggregationPolicy: prepared.input.policy, evidencePolicy,
          supersedes: latest ? { facilityReportId: latest.facility.facilityReportId, revision: latest.facility.revision } : null },
        evidenceSelections: reports.map((report) => {
          const issues = preparedEvidence.issues.filter((issue) => issue.studentId === report.facts.studentId)
            .map(({ evidenceId, reason }) => ({ evidenceId, reason }));
          return { studentId: report.facts.studentId, reportId: report.reportId, revision: report.revision,
            status: evidencePolicy === null ? "unconfigured" : issues.some((issue) => issue.reason !== "selection_limit") ? "metadata_unavailable" : "prepared",
            intentIds: intents.filter((intent) => intent.studentId === report.facts.studentId).map((intent) => intent.intentId), issues };
        }),
      };
      await transaction.putBundle(copy(bundle), copy(intents));
      if (selectionState !== null) await transaction.putEvidenceSelection(copy(selectionState));
      await transaction.putSlot({ slot, outcome: "published", inputSemanticHash: prepared.inputSemanticHash,
        policyHash: prepared.policyHash, facilityRevision: revision, evaluatedAt: publishedAt, dataCutoff: plan.dataCutoff });
      return { status: "published", bundle: copy(bundle) };
    });
  } catch { return { status: "retryable_error", reason: "repository_failed" }; }
  if ("bundle" in result && evidencePolicy !== null)
    await dispatchPendingReportEvidence(ports, plan.period.facilityId, plan.period.serviceDate, evidencePolicy.dispatchTimeoutMs, result.status !== "published");
  return result;
}

/** Internal system-job entrypoint, not an authenticated HTTP handler or an operating scheduler. */
export async function runReportPublication(ports: ReportPublicationPorts,
  request: { readonly schedule: ReportSchedule; readonly slot: ReportPublicationSlot; readonly evidencePolicy: ReportEvidencePolicy | null }): Promise<ReportPublicationResult> {
  if (!isServiceRecord(request) || !isServiceRecord(request.schedule)) return { status: "invalid_configuration", reason: "invalid_trigger" };
  try { request = copy(request); } catch { return { status: "invalid_configuration", reason: "invalid_trigger" }; }
  if (!isEvidencePolicy(request.evidencePolicy)) return { status: "invalid_configuration", reason: "invalid_evidence_policy" };
  let now: string;
  try { now = ports.clock.now(); } catch { return { status: "invalid_configuration", reason: "invalid_clock" }; }
  const plan = planReportTrigger(request.schedule, request.slot, now);
  if (plan.status !== "due") return plan;
  let recoveredFirst: PublishedReportBundle | undefined;
  if (request.slot === "supplement_02") {
    let latest: PublishedReportBundle | null;
    try { latest = await ports.repository.getLatest(plan.period.facilityId, plan.period.serviceDate); }
    catch { return { status: "retryable_error", reason: "repository_failed" }; }
    if (latest === null) {
      const recovery = await publishSlot(ports, request.schedule, "first_22", request.evidencePolicy, now);
      if (!("bundle" in recovery)) return recovery;
      recoveredFirst = recovery.bundle;
    }
  }
  const result = await publishSlot(ports, request.schedule, request.slot, request.evidencePolicy, now);
  return recoveredFirst ? { ...result, recoveredFirst } : result;
}
