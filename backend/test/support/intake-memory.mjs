import { deserialize, serialize } from "node:v8";

const copy = (value) => deserialize(serialize(value));
const eventKey = (id, revision) => JSON.stringify([id, revision]);

/** Test-only serializable fixture. This is not a durable repository or a production fallback. */
export class IntakeMemoryRepository {
  #state = { captures: new Map(), observations: new Map(), aliases: new Map(), events: new Map() };
  #tail = Promise.resolve();
  failBeforeCommit = false;
  failAfterWrites = null;
  transactions = 0;

  snapshot() { return copy(this.#state); }

  async transaction(operation) {
    const previous = this.#tail;
    let release;
    this.#tail = new Promise((resolve) => { release = resolve; });
    await previous;
    this.transactions += 1;
    const state = copy(this.#state);
    let writes = 0;
    const write = () => {
      writes += 1;
      if (this.failAfterWrites !== null && writes >= this.failAfterWrites) throw new Error("Injected fixture write failure");
    };
    const transaction = {
      getCapture: async (id) => copy(state.captures.get(id) ?? null),
      putCapture: async (record) => { state.captures.set(record.submission.captureId, copy(record)); write(); },
      getObservation: async (id) => copy(state.observations.get(state.aliases.get(id) ?? id) ?? null),
      getObservationRevision: async (id, revision) => copy([...state.observations.values()].find((record) =>
        record.revision.submission.captureId === id && record.revision.submission.analysisRevision === revision) ?? null),
      listCaptureObservations: async (id) => copy([...state.observations.values()].filter((record) => record.revision.submission.captureId === id)),
      putObservation: async (record) => { state.observations.set(record.revision.submission.observationId, copy(record)); write(); },
      putObservationAlias: async (alias, canonical) => { state.aliases.set(alias, canonical); write(); },
      getSessionEvent: async (id, revision) => copy(state.events.get(eventKey(id, revision)) ?? null),
      listEventRevisions: async (id) => copy([...state.events.values()].filter((event) => event.eventId === id)),
      listSessionEvents: async (id) => copy([...state.events.values()].filter((event) => event.sessionId === id)),
      putSessionEvent: async (record) => { state.events.set(eventKey(record.eventId, record.eventRevision), copy(record)); write(); },
    };
    try {
      const result = await operation(transaction);
      if (this.failBeforeCommit) throw new Error("Injected fixture commit failure");
      this.#state = state;
      return result;
    } finally { release(); }
  }
}
