export interface StudyStorageStatus {
  readonly persistence: "checking" | "granted" | "denied" | "unsupported" | "failed";
  readonly usageBytes: number | null; readonly quotaBytes: number | null;
  readonly estimate: "available" | "unsupported" | "failed";
}
export const emptyStudyStorageStatus: StudyStorageStatus = Object.freeze({ persistence: "checking", usageBytes: null, quotaBytes: null, estimate: "unsupported" });
/** Persistence reduces eviction risk; it does not claim backup, available OS-folder capacity or immunity to user deletion. */
export async function inspectStudyStorage(manager: Pick<StorageManager, "persist" | "estimate"> | undefined = globalThis.navigator?.storage): Promise<StudyStorageStatus> {
  let persistence: StudyStorageStatus["persistence"] = "unsupported", estimate: StudyStorageStatus["estimate"] = "unsupported";
  let usageBytes: number | null = null, quotaBytes: number | null = null;
  if (typeof manager?.persist === "function") {
    try { const result = await manager.persist(); persistence = result === true ? "granted" : result === false ? "denied" : "failed"; }
    catch { persistence = "failed"; }
  }
  if (typeof manager?.estimate === "function") {
    try {
      const value = await manager.estimate();
      if (!Number.isFinite(value.usage) || !Number.isFinite(value.quota) || value.usage! < 0 || value.quota! < 0) throw new Error();
      usageBytes = value.usage!; quotaBytes = value.quota!; estimate = "available";
    } catch { estimate = "failed"; }
  }
  return Object.freeze({ persistence, usageBytes, quotaBytes, estimate });
}
