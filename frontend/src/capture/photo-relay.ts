import { useEffect } from "react";
import { photoUnavailable, pollPhoto, sendPhoto } from "../photo-relay/transport.ts";
import type { CaptureWorkspaceController } from "./workspace-controller.ts";

export function useLocalPhotoRelay(controller: CaptureWorkspaceController | null) {
  useEffect(() => {
    if (!controller) return;
    const lifetime = new AbortController();
    async function pass(): Promise<boolean> {
      const scope = controller?.captureDeliveryScope();
      const grant = scope?.currentGrant();
      if (!scope || !grant || !navigator.onLine) return false;
      const signal = AbortSignal.any([scope.signal, lifetime.signal, AbortSignal.timeout(15_000)]);
      const offer = await pollPhoto(grant.owner, signal);
      if (offer === null || signal.aborted || !scope.currentGrant()) return false;
      const result = await controller?.readRelayPhoto(offer, (bytes, permit, image) => sendPhoto(offer, bytes, permit, image), signal);
      if (!result || signal.aborted || !scope.currentGrant()) return false;
      if (result.status !== "failed") return true;
      if (result.reason === "permission_required" || result.reason === "expired") {
        await photoUnavailable(offer, result.reason, signal);
        return true;
      }
      if (["missing", "file_conflict", "index_conflict"].includes(result.reason)) {
        await photoUnavailable(offer, "not_found", signal);
        return true;
      }
      return false;
    }

    let timer: number;
    const schedule = (delay: number) => {
      timer = window.setTimeout(() => {
        void pass().catch(() => false).then(handled => {
          if (!lifetime.signal.aborted) schedule(handled ? 150 : 7_000 + Math.random() * 2_000);
        });
      }, delay);
    };
    schedule(Math.random() * 7_000);
    return () => { lifetime.abort(); window.clearTimeout(timer); };
  }, [controller]);
}
