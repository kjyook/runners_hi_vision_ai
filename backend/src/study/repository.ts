import type {
  RecordedSessionEvent, StudyCommandReceipt, StudySessionCommand, StudySessionStateRecord, StudyStudentScope,
} from "@runners-high/contracts";

export interface StoredStudyCommand {
  readonly accountId: string;
  readonly command: StudySessionCommand;
  readonly receipt: StudyCommandReceipt;
}
/** One serializable transaction atomically persists state + event + idempotency receipt. */
export interface StudySessionTransaction {
  getState(scope: StudyStudentScope): StudySessionStateRecord | null;
  getCommand(commandId: string): StoredStudyCommand | null;
  putState(state: StudySessionStateRecord): void;
  appendEvent(event: RecordedSessionEvent): void;
  putCommand(command: StoredStudyCommand): void;
  listEvents(sessionId: string): readonly RecordedSessionEvent[];
}
export interface StudySessionRepository {
  /** No awaited network or file callbacks inside the DB transaction. Detached records only. */
  transaction<T>(operation: (tx: StudySessionTransaction) => T): Promise<T>;
}
/** Deliberate failure before commit; the adapter must preserve it and roll back all mutations. */
export class StudySessionTransactionAbort extends Error {
  constructor() { super("Study session transaction aborted"); this.name = "StudySessionTransactionAbort"; }
}
