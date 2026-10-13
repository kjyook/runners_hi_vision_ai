import type { VisionWorkerCommand, VisionWorkerResponse } from "./protocol";
import type { VisionAdapter } from "./adapter";
import { createFixtureAdapter, type FixtureId } from "./fixtures";
import { loadAdapter } from "./registry";

let adapter: VisionAdapter | null = null;
let busy = false;
let activeRequestId: string | null = null;
function post(message: VisionWorkerResponse) { globalThis.postMessage(message); }
globalThis.addEventListener("message", async (event: MessageEvent<VisionWorkerCommand & { fixtureId?: FixtureId }>) => {
  const command = event.data;
  if (busy) {
    post({ type: "error", requestId: command.requestId, status: "runtime_error", reasonCode: "worker_busy" });
    return;
  }
  busy = true;
  activeRequestId = command.requestId;
  try {
    if (command.type === "prepare") {
      await adapter?.dispose();
      adapter = command.fixture ? createFixtureAdapter(command.adapterId, command.fixtureId) : await loadAdapter(command.adapterId);
      const preparation = await adapter.prepare({ profile: command.profile, deviceProfile: command.deviceProfile, assetBaseUrl: command.assetBaseUrl, useBrowserCache: command.useBrowserCache, onProgress: (progress) => {
        if (activeRequestId !== null) post({ type: "progress", requestId: activeRequestId, progress });
      } });
      post({ type: "prepared", requestId: command.requestId, preparation });
    } else if (command.type === "analyze") {
      if (!adapter) throw new Error("adapter_not_prepared");
      const analysis = await adapter.analyze(command.image, command.context);
      post({ type: "analyzed", requestId: command.requestId, analysis });
    } else {
      await adapter?.dispose();
      adapter = null;
      post({ type: "disposed", requestId: command.requestId });
    }
  } catch (error) {
    const known = error && typeof error === "object" ? error as { status?: string; reasonCode?: string } : null;
    post({ type: "error", requestId: command.requestId, status: known?.status ?? (command.type === "prepare" ? "load_error" : "runtime_error"), reasonCode: known?.reasonCode ?? (command.type === "prepare" ? "adapter_prepare_failed" : "adapter_execution_failed") });
  } finally { activeRequestId = null; busy = false; }
});
