import { canonicalStudyInterval, validateTeacherIntervalEvidenceList, type TeacherIntervalEvidenceRef, type TeacherIntervalEvidenceTarget } from "@runners-high/contracts";
import type { IntervalEvidenceFailure, IntervalEvidenceSource } from "./source.ts";

export type SelectedImage = { readonly ref: TeacherIntervalEvidenceRef; readonly status: "loading" | "expired" | "unavailable" | "retryable_error" }
  | { readonly ref: TeacherIntervalEvidenceRef; readonly status: "ready"; readonly url: string };
export type SelectedEvidenceState = { readonly status: "idle" | "loading" | "available" | "empty" | IntervalEvidenceFailure["status"];
  readonly images: readonly SelectedImage[] };
export interface SelectedEvidencePorts {
  now(): number;
  monotonicNow(): number;
  set(callback: () => void, delayMs: number): unknown;
  clear(token: unknown): void;
  createURL(blob: Blob): string;
  revokeURL(url: string): void;
}
export const browserSelectedEvidencePorts: SelectedEvidencePorts = {
  now: Date.now, monotonicNow: () => globalThis.performance.now(), set: (callback, delay) => globalThis.setTimeout(callback, delay), clear: token => globalThis.clearTimeout(token as ReturnType<typeof globalThis.setTimeout>),
  createURL: blob => URL.createObjectURL(blob), revokeURL: url => URL.revokeObjectURL(url),
};
const key = (ref: TeacherIntervalEvidenceRef) => canonicalStudyInterval([ref.assetId, ref.evidenceId, ref.contentHash]);
const signature = (refs: readonly TeacherIntervalEvidenceRef[]) => canonicalStudyInterval(refs);
const permissionFailure = (status: string) => status === "forbidden" || status === "scope_changed";
/** One component-owned lifecycle. Neither bytes nor object URLs survive its target/caller generation. */
export class SelectedIntervalEvidenceController<Target extends TeacherIntervalEvidenceTarget> {
  private state: SelectedEvidenceState = { status: "idle", images: [] };
  private readonly listeners = new Set<() => void>();
  private epoch = 0; private request: AbortController | null = null; private access: AbortController | null = null;
  private readonly reads = new Map<string, AbortController>();
  private poll: unknown = null; private expiry: unknown = null;
  private target: Target | null = null; private caller = ""; private directory: string | null = null;
  private refs: readonly TeacherIntervalEvidenceRef[] = [];
  private readonly firstExpiry = new Map<string, { readonly capturedAt: string; readonly expiresAt: string; readonly deadline: number }>();
  constructor(private readonly source: IntervalEvidenceSource<Target>, private readonly deny: () => void,
    private readonly ports: SelectedEvidencePorts = browserSelectedEvidencePorts) {}
  snapshot = () => this.state;
  subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  private publish(state: SelectedEvidenceState) { this.state = Object.freeze({ ...state, images: Object.freeze([...state.images]) }); this.listeners.forEach(fn => fn()); }
  private current(epoch: number) { return this.epoch === epoch && this.request !== null && !this.request.signal.aborted; }
  private revoke(images: readonly SelectedImage[]) { for (const image of images) if (image.status === "ready") this.ports.revokeURL(image.url); }
  private stop() {
    this.epoch++; this.request?.abort(); this.access?.abort(); this.request = this.access = null;
    for (const abort of this.reads.values()) abort.abort(); this.reads.clear();
    if (this.poll !== null) this.ports.clear(this.poll); if (this.expiry !== null) this.ports.clear(this.expiry); this.poll = this.expiry = null;
    this.revoke(this.state.images);
  }
  close = () => { this.stop(); this.target = null; this.caller = ""; this.refs = []; this.directory = null; this.firstExpiry.clear(); this.publish({ status: "idle", images: [] }); };
  private fail(status: IntervalEvidenceFailure["status"]) {
    this.stop(); this.publish({ status, images: [] }); if (permissionFailure(status)) this.deny();
  }
  private checkedRefs(refs: readonly TeacherIntervalEvidenceRef[], directoryVersion: string): readonly TeacherIntervalEvidenceRef[] | null {
    const target = this.target; if (!target) return null;
    // The same shared codec bounds references/proof for every structural source adapter.
    const checked = validateTeacherIntervalEvidenceList({ schemaVersion: 1, status: "available",
      target: { facilityId: target.facilityId, serviceDate: target.serviceDate, studentId: target.studentId }, directoryVersion, refs });
    if (!checked.ok) return null;
    const out: TeacherIntervalEvidenceRef[] = [];
    for (const ref of checked.value.refs) {
      const id = key(ref), original = this.firstExpiry.get(id);
      // Revalidation cannot rewrite a physical selection's capture time or extend its first server TTL.
      if (original && original.capturedAt !== ref.capturedAt) return null;
      const expiresAt = original && original.expiresAt < ref.expiresAt ? original.expiresAt : ref.expiresAt;
      const wall = this.ports.now(), mono = this.ports.monotonicNow(); if (!Number.isFinite(wall) || !Number.isFinite(mono)) return null;
      const candidateDeadline = mono + Math.max(0, Date.parse(expiresAt) - wall);
      const deadline = original ? Math.min(original.deadline, candidateDeadline) : candidateDeadline;
      if (!this.firstExpiry.has(id) && this.firstExpiry.size >= 256) return null;
      this.firstExpiry.set(id, { capturedAt: ref.capturedAt, expiresAt, deadline }); out.push(Object.freeze({ ...ref, expiresAt }));
    }
    return out;
  }
  async open(target: Target, caller: string): Promise<void> {
    const changed = this.target === null || this.caller !== caller || canonicalStudyInterval(this.target) !== canonicalStudyInterval(target);
    this.stop(); if (changed) this.firstExpiry.clear();
    this.target = globalThis.structuredClone(target); this.caller = caller; this.directory = null; this.refs = [];
    const pinned = this.target, epoch = this.epoch, request = new AbortController(); this.request = request;
    this.publish({ status: "loading", images: [] });
    if (!caller) { this.fail("forbidden"); return; }
    try {
      const result = await this.source.list(pinned, request.signal); if (!this.current(epoch)) return;
      if (result.status !== "available") { this.fail(result.status); return; }
      if (canonicalStudyInterval(result.target) !== canonicalStudyInterval(pinned)) { this.fail("retryable_error"); return; }
      const refs = this.checkedRefs(result.refs, result.directoryVersion); if (!refs) { this.fail("retryable_error"); return; }
      this.directory = result.directoryVersion; this.refs = refs;
      this.publish({ status: refs.length ? "available" : "empty", images: refs.map(ref => ({ ref, status: this.expired(ref) ? "expired" : "loading" })) });
      this.scheduleAccess(epoch); this.scheduleExpiry(epoch);
      // A controller needs only one image slot, including when the server's read capacity is one.
      for (const ref of refs) {
        if (!this.current(epoch)) return;
        const id = key(ref);
        if (this.expired(ref)) { this.replace(id, { ref, status: "expired" }); continue; }
        const read = new AbortController(); this.reads.set(id, read);
        try {
          const image = await this.source.read(pinned, ref, result.directoryVersion, AbortSignal.any([request.signal, read.signal]));
          if (!this.current(epoch)) return;
          if (read.signal.aborted) continue;
          if (permissionFailure(image.status)) { this.fail(image.status as "forbidden" | "scope_changed"); return; }
          if (this.expired(ref)) { this.replace(id, { ref, status: "expired" }); continue; }
          if (image.status === "available") {
            const url = this.ports.createURL(image.blob);
            if (!this.current(epoch) || this.expired(ref)) { this.ports.revokeURL(url); if (this.current(epoch)) this.replace(id, { ref, status: "expired" }); continue; }
            this.replace(id, { ref, status: "ready", url });
          } else this.replace(id, { ref, status: image.status === "expired" ? "expired" : image.status === "unavailable" ? "unavailable" : "retryable_error" });
        } catch { if (this.current(epoch) && !read.signal.aborted) this.replace(id, { ref, status: "retryable_error" }); }
        finally { if (this.reads.get(id) === read) this.reads.delete(id); }
      }
    } catch { if (this.current(epoch)) this.fail("retryable_error"); }
  }
  private expired(ref: TeacherIntervalEvidenceRef) {
    const wall = this.ports.now(), mono = this.ports.monotonicNow(), original = this.firstExpiry.get(key(ref));
    return !Number.isFinite(wall) || !Number.isFinite(mono) || wall >= Date.parse(ref.expiresAt) || original !== undefined && mono >= original.deadline;
  }
  private replace(id: string, image: SelectedImage) {
    const before = this.state.images.find(v => key(v.ref) === id); if (!before) { if (image.status === "ready") this.ports.revokeURL(image.url); return; }
    if (before.status === "ready") this.ports.revokeURL(before.url);
    this.publish({ status: "available", images: this.state.images.map(v => key(v.ref) === id ? image : v) });
  }
  imageFailed = (ref: TeacherIntervalEvidenceRef, url: string) => {
    const current = this.state.images.find(image => key(image.ref) === key(ref));
    if (current?.status === "ready" && current.url === url) this.replace(key(ref), { ref: current.ref, status: "unavailable" });
  };
  private scheduleExpiry(epoch: number) {
    if (this.expiry !== null) this.ports.clear(this.expiry); this.expiry = null;
    for (const ref of this.refs) if (this.expired(ref)) { this.reads.get(key(ref))?.abort(); this.replace(key(ref), { ref, status: "expired" }); }
    const future = this.refs.filter(ref => !this.expired(ref)).map(ref => Math.min(Date.parse(ref.expiresAt) - this.ports.now(), this.firstExpiry.get(key(ref))!.deadline - this.ports.monotonicNow())); if (!future.length) return;
    this.expiry = this.ports.set(() => {
      this.expiry = null; if (!this.current(epoch)) return;
      this.scheduleExpiry(epoch);
    }, Math.min(2_147_483_647, Math.max(0, Math.min(...future))));
  }
  private scheduleAccess(epoch: number) {
    this.poll = this.ports.set(() => { this.poll = null; void this.revalidate(epoch); }, 5_000);
  }
  private async revalidate(epoch: number) {
    if (!this.current(epoch) || this.target === null || this.access) return;
    const target = this.target, access = new AbortController(); this.access = access;
    try {
      const result = await this.source.list(target, access.signal); if (!this.current(epoch) || access.signal.aborted) return;
      if (result.status !== "available") { this.fail(result.status); return; }
      if (canonicalStudyInterval(result.target) !== canonicalStudyInterval(target)) { this.fail("retryable_error"); return; }
      if (result.directoryVersion !== this.directory) { this.fail("scope_changed"); return; }
      const refs = this.checkedRefs(result.refs, result.directoryVersion); if (!refs) { this.fail("retryable_error"); return; }
      if (signature(refs) !== signature(this.refs)) { await this.open(target, this.caller); return; }
      this.scheduleExpiry(epoch); this.scheduleAccess(epoch);
    } catch { if (this.current(epoch)) this.fail("retryable_error"); }
    finally { if (this.access === access) this.access = null; }
  }
}
