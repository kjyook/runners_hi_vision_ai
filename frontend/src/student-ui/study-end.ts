import type { ResumeCaptureAfterRejectedEnd } from "../capture/workspace-controller.ts";
import type { StudyWorkspaceController } from "../study/controller.ts";

type EndStudySource = Pick<StudyWorkspaceController, "getSnapshot" | "command">;
export type BeforeStudyEnd = () => Promise<ResumeCaptureAfterRejectedEnd | null> | undefined;

export async function endStudySession(study: EndStudySource, sessionId: string, beforeEnd: BeforeStudyEnd) {
  const initial = study.getSnapshot().study;
  if (initial.snapshot?.session?.sessionId !== sessionId || !initial.allowedActions.includes("end")) return "changed";
  const restore = await beforeEnd();
  const prepared = study.getSnapshot().study;
  // The local STOP wait must not retarget END to a new session opened in another tab.
  if (prepared.snapshot?.session?.sessionId !== sessionId) return "changed";
  const submitted = await study.command("end");
  const result = study.getSnapshot().study;
  if (result.pendingCommand || result.phase === "uncertain" || result.phase === "sending") return "pending";
  if (result.snapshot?.session?.sessionId !== sessionId) return "changed";
  if (result.snapshot.session.state === "ended") return "ended";
  // command() reports transport admission, including conflicts. A ready snapshot with an
  // explicit conflict, or a command that was never sent, is safe to consider for restoration.
  if (restore && result.captureAllowedBySession && (!submitted || result.phase === "ready" && result.issue !== null)) {
    try { if (await restore()) return "restored"; } catch { /* Show the manual continuation controls. */ }
  }
  return "rejected";
}
