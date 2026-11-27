import { useEffect } from "react";
import { photoUnavailable, pollPhoto, sendPhoto } from "../photo-relay/transport.ts";
import type { CaptureWorkspaceController } from "./workspace-controller.ts";

export function useLocalPhotoRelay(controller: CaptureWorkspaceController | null) {
  useEffect(() => {
    if (!controller) return;
    const lifetime = new AbortController();
    async function pass() {
      const scope = controller?.captureDeliveryScope();
      const grant = scope?.currentGrant();
      if (!scope || !grant || !navigator.onLine) return;
      const signal = AbortSignal.any([scope.signal, lifetime.signal, AbortSignal.timeout(15_000)]);
      const offer = await pollPhoto(grant.owner, signal);
      if (offer === null || signal.aborted || !scope.currentGrant()) return;
      const result = await controller?.readRelayPhoto(offer, (bytes, permit) => sendPhoto(offer, bytes, permit), signal);
      if (result?.status !== "failed" || signal.aborted || !scope.currentGrant()) return;
      if (result.reason === "permission_required" || result.reason === "expired")
        await photoUnavailable(offer, result.reason, signal);
      if (["missing", "file_conflict", "index_conflict"].includes(result.reason))
        await photoUnavailable(offer, "not_found", signal);
    }

    let timer: number;
    const schedule = (delay: number) => {
      timer = window.setTimeout(() => {
        void pass().catch(() => undefined).finally(() => {
          if (!lifetime.signal.aborted) schedule(7_000 + Math.random() * 2_000);
        });
      }, delay);
    };
    schedule(Math.random() * 7_000);
    return () => { lifetime.abort(); window.clearTimeout(timer); };
  }, [controller]);
}
