import { deserialize, serialize } from "node:v8";
import { aggregationFixture } from "./aggregation-fixtures.mjs";

const copy = (value) => deserialize(serialize(value));
const key = (...values) => JSON.stringify(values);

/** Test-only detached, serializable storage. It is neither durable nor a production fallback. */
export class ReportMemoryRepository {
  #state = { bundles: new Map(), studentReports: new Map(), slots: new Map(), intents: new Map(), evidenceSelections: new Map() };
  #tail = Promise.resolve();
  failAfterWrites = null;
  failBeforeCommit = false;
  failDispatchRecord = false;
  transactions = 0;

  snapshot() { return copy(this.#state); }
  async #exclusive(operation) {
    const previous = this.#tail; let release;
    this.#tail = new Promise((resolve) => { release = resolve; });
    await previous;
    try { return await operation(); } finally { release(); }
  }
  #latest(state, facilityId, serviceDate) {
    return [...state.bundles.values()].filter((bundle) => bundle.facility.roster.period.facilityId === facilityId
      && bundle.facility.roster.period.serviceDate === serviceDate).sort((a, b) => b.facility.revision - a.facility.revision)[0] ?? null;
  }
  async getLatest(facilityId, serviceDate) { return copy(this.#latest(this.#state, facilityId, serviceDate)); }
  async getRevision(facilityId, serviceDate, revision) { return copy(this.#state.bundles.get(key(facilityId, serviceDate, revision)) ?? null); }
  async transaction(facilityId, serviceDate, operation) {
    return this.#exclusive(async () => {
      this.transactions++; const state = copy(this.#state); let writes = 0;
      const write = () => { if (this.failAfterWrites !== null && ++writes >= this.failAfterWrites) throw new Error("Injected write failure"); };
      const transaction = {
        getLatest: async () => copy(this.#latest(state, facilityId, serviceDate)),
        getSlot: async (slot) => copy(state.slots.get(key(facilityId, serviceDate, slot)) ?? null),
        getRevision: async (revision) => copy(state.bundles.get(key(facilityId, serviceDate, revision)) ?? null),
        putBundle: async (bundle, intents) => {
          const bundleKey = key(facilityId, serviceDate, bundle.facility.revision);
          if (state.bundles.has(bundleKey)) throw new Error("Immutable bundle already exists");
          for (const report of bundle.reports) {
            const reportKey = key(report.reportId, report.revision);
            if (state.studentReports.has(reportKey)) throw new Error("Immutable student report already exists");
            state.studentReports.set(reportKey, copy(report)); write();
          }
          for (const intent of intents) {
            if (state.intents.has(intent.intentId)) throw new Error("Immutable evidence intent already exists");
            state.intents.set(intent.intentId, { intent: copy(intent), status: "pending", requestId: null, attempts: 0, lastAttemptAt: null }); write();
          }
          state.bundles.set(bundleKey, copy(bundle)); write();
        },
        putSlot: async (record) => {
          const slotKey = key(facilityId, serviceDate, record.slot);
          if (state.slots.has(slotKey)) throw new Error("Immutable slot already exists");
          state.slots.set(slotKey, copy(record)); write();
        },
        getEvidenceSelection: async (workId) => copy(state.evidenceSelections.get(workId) ?? null),
        putEvidenceSelection: async (selection) => {
          const existing = state.evidenceSelections.get(selection.work.workId);
          if (existing && JSON.stringify(existing.work) !== JSON.stringify(selection.work)) throw new Error("Immutable selection work changed");
          state.evidenceSelections.set(selection.work.workId, copy(selection)); write();
        },
        putEvidenceIntent: async (intent) => {
          if (state.intents.has(intent.intentId)) throw new Error("Immutable evidence intent already exists");
          state.intents.set(intent.intentId, { intent: copy(intent), status: "pending", requestId: null, attempts: 0, lastAttemptAt: null }); write();
        },
      };
      const result = await operation(transaction);
      if (this.failBeforeCommit) throw new Error("Injected commit failure");
      this.#state = state; return copy(result);
    });
  }
  async listPendingEvidence(facilityId, serviceDate) {
    return copy([...this.#state.intents.values()].filter((entry) => entry.status === "pending"
      && entry.intent.facilityId === facilityId && entry.intent.serviceDate === serviceDate).map((entry) => entry.intent));
  }
  async listPendingEvidenceSelections(facilityId, serviceDate) {
    return copy([...this.#state.evidenceSelections.values()].filter((entry) => entry.work.facilityId === facilityId
      && entry.work.serviceDate === serviceDate && entry.resolutions.some((resolution) => resolution.status === "pending_metadata")));
  }
  async recordEvidenceDispatch(records) {
    return this.#exclusive(async () => {
      if (this.failDispatchRecord) throw new Error("Injected dispatch record failure");
      const state = copy(this.#state);
      for (const record of records) {
        const current = state.intents.get(record.intentId); if (!current) throw new Error("Unknown evidence intent");
        if (current.status !== "pending") continue;
        state.intents.set(record.intentId, { ...current, status: record.status, requestId: record.requestId,
          attempts: current.attempts + 1, lastAttemptAt: record.attemptedAt });
      }
      this.#state = state;
    });
  }
}

export const firstAt = "2026-11-03T13:00:00.000Z";
export const supplementAt = "2026-11-03T17:00:00.000Z";
export const testEvidencePolicy = {
  version: "test-evidence-v1", strategy: "finding_order_round_robin", maxPerStudent: 2, maxPerReport: 3,
  maxBytesPerReport: 300, maxBytesPerImage: 100, metadataTimeoutMs: 100, dispatchTimeoutMs: 100,
};
export function createPublicationFixture(states = Array(5).fill("yes")) {
  const input = aggregationFixture(states); input.period.end = firstAt; input.window.end = firstAt;
  const fixture = { input, now: firstAt, readFailure: false, dispatchFailure: false,
    reads: [], metadataRequests: [], dispatches: [], repository: new ReportMemoryRepository() };
  fixture.schedule = { period: copy(input.period), firstDataCutoff: firstAt, supplementDataCutoff: supplementAt };
  fixture.ports = {
    clock: { now: () => fixture.now }, repository: fixture.repository,
    input: { read: async (request) => {
      fixture.reads.push(copy(request)); if (fixture.readFailure) throw new Error("Injected read failure");
      return { ...copy(fixture.input), dataCutoff: request.dataCutoff };
    } },
    evidence: {
      resolveMetadata: async (candidates) => {
        fixture.metadataRequests.push(copy(candidates));
        return candidates.flatMap((candidate) => {
          const capture = fixture.input.captures.find((item) => item.submission.studentId === candidate.studentId
            && item.submission.imageRef?.evidenceId === candidate.evidenceId && item.submission.imageRef.contentHash === candidate.contentHash);
          return capture ? [{ facilityId: candidate.facilityId, studentId: candidate.studentId, evidenceId: candidate.evidenceId, contentHash: candidate.contentHash,
            captureId: capture.submission.captureId, deviceId: capture.submission.deviceId, byteSize: 100, mimeType: "image/jpeg" }] : [];
        });
      },
      dispatch: async (intents) => {
        fixture.dispatches.push(copy(intents)); if (fixture.dispatchFailure) throw new Error("Student device offline");
        return intents.map((intent) => ({ intentId: intent.intentId, status: "request_registered", requestId: `request-${intent.intentId}` }));
      },
    },
  };
  fixture.request = (slot = "first_22", evidencePolicy = null) => ({ schedule: copy(fixture.schedule), slot, evidencePolicy: copy(evidencePolicy) });
  return fixture;
}
