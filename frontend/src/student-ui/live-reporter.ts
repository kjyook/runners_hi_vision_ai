import type { CaptureSubmission, ObservationEnvelope, SupervisionLiveReport } from "@runners-high/contracts";
import type { StudyWorkspaceController } from "../study/controller.ts";
import { request } from "../ui/http.ts";

// SPEC-018-WI-03/05: 학생 기기가 1분마다 가장 최근 판독(다섯 관찰 값)을 감독관 실시간 판정용으로 보낸다(ADR-0011 결정 5·14).
// 사진은 보내지 않고 사진 ID(captureId)만 근거 참조로 보낸다(결정 6). 15분 구간 동기화(팀)는 그대로 별도로 동작한다.

export const LIVE_REPORT_PERIOD_MS = 60_000;
/** 이보다 오래된 판독은 보내지 않는다(서버는 보고가 끊기면 연결 끊김으로 표시). */
export const LIVE_REPORT_FRESH_MS = 180_000;

export type LiveReporterPhase = "idle" | "waiting" | "sent" | "failed";
export interface LiveReporterState { readonly phase: LiveReporterPhase; readonly lastSentAt: number | null; readonly issue: string | null }

type StudySource = Pick<StudyWorkspaceController, "captureBinding" | "getSnapshot">;
type Send = (body: SupervisionLiveReport) => Promise<unknown>;

const defaultSend: Send = (body) => request("/api/supervision/live-status", { method: "POST", body });

export class LiveStatusReporter {
  private latest: { envelope: ObservationEnvelope; sessionId: string; capturedAt: string; receivedAt: number } | null = null;
  private generation = 0;
  private sentObservationId: string | null = null;
  private timer: ReturnType<typeof setInterval> | null = null;
  private sending = false;
  private state: LiveReporterState = { phase: "idle", lastSentAt: null, issue: null };
  private readonly listeners = new Set<() => void>();

  constructor(private readonly study: StudySource, private readonly send: Send = defaultSend, private readonly now: () => number = Date.now) {}

  readonly subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  readonly getSnapshot = () => this.state;

  start(): void {
    if (this.timer) return;
    this.timer = setInterval(() => { void this.tick(); }, LIVE_REPORT_PERIOD_MS);
    this.publish({ phase: "waiting" });
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    this.latest = null;
    this.sentObservationId = null;
    this.generation++;
    this.publish({ phase: "idle", lastSentAt: null, issue: null });
  }

  /** 촬영 화면이 판독을 기기에 저장할 때마다 부른다. 첫 판독은 바로 보낸다. */
  observe(envelope: ObservationEnvelope, capture: Pick<CaptureSubmission, "sessionId" | "capturedAt">): void {
    const binding = this.study.captureBinding();
    if (!this.timer || !binding || capture.sessionId !== binding.sessionId
      || envelope.scope.facilityId !== binding.facilityId || envelope.scope.studentId !== binding.studentId
      || envelope.scope.deviceId !== binding.deviceId) return;
    this.latest = { envelope, sessionId: capture.sessionId, capturedAt: capture.capturedAt, receivedAt: this.now() };
    if (this.state.lastSentAt === null) void this.tick();
  }

  /** 새 판독이 있고 이 기기가 진행 중인 팀 학습 세션의 기록 기기일 때만 보낸다. */
  async tick(): Promise<boolean> {
    const latest = this.latest;
    if (!this.timer || this.sending || !latest || this.now() - latest.receivedAt > LIVE_REPORT_FRESH_MS) return false;
    const { envelope, sessionId, capturedAt } = latest;
    const sub = envelope.submission;
    if (sub.observationId === this.sentObservationId) return false;
    const binding = this.study.captureBinding();
    if (!binding || this.study.getSnapshot().study.snapshot?.session?.state !== "active") return false;
    if (sessionId !== binding.sessionId || envelope.scope.facilityId !== binding.facilityId
      || envelope.scope.studentId !== binding.studentId || envelope.scope.deviceId !== binding.deviceId) return false;
    const generation = this.generation;
    const current = () => this.generation === generation && this.study.captureBinding()?.sessionId === sessionId;
    const ok = sub.inferenceStatus === "success" && sub.factors !== null;
    const body: SupervisionLiveReport = {
      schemaVersion: 1, facilityId: binding.facilityId, studentId: binding.studentId, sessionId: binding.sessionId,
      deviceId: binding.deviceId, reportId: sub.observationId, capturedAt,
      analysis: ok ? "ok" : "unavailable",
      factors: ok && sub.factors ? {
        person_visible: sub.factors.person_visible, phone_interaction: sub.factors.phone_interaction, head_down: sub.factors.head_down,
        reading_or_writing: sub.factors.reading_or_writing, desk_resting: sub.factors.desk_resting,
      } : null,
      evidenceRef: sub.captureId,
    };
    this.sending = true;
    try {
      await this.send(body);
      if (!current()) return false;
      this.sentObservationId = sub.observationId;
      this.publish({ phase: "sent", lastSentAt: this.now(), issue: null });
      return true;
    } catch (e) {
      if (current()) this.publish({ phase: "failed", issue: e instanceof Error ? e.message : "보고하지 못했습니다." });
      return false;
    } finally {
      this.sending = false;
    }
  }

  private publish(patch: Partial<LiveReporterState>): void {
    this.state = { ...this.state, ...patch };
    for (const l of this.listeners) { try { l(); } catch { /* 화면 오류는 보고와 무관 */ } }
  }
}
