import { useEffect } from "react";
import { photoUnavailable, pollPhoto, sendPhoto } from "../photo-relay/transport.ts";
import type { CaptureWorkspaceController } from "./workspace-controller.ts";

export function useLocalPhotoRelay(controller: CaptureWorkspaceController | null) {
  useEffect(() => {
    if (!controller) return;
    const workspace = controller;
    const lifetime = new AbortController();
    async function pass(): Promise<boolean> {
      const scope = workspace.captureDeliveryScope();
      const grant = scope?.currentGrant();
      if (!scope || !grant || !navigator.onLine) return false;
      const signal = AbortSignal.any([scope.signal, lifetime.signal, AbortSignal.timeout(15_000)]);
      const offer = await pollPhoto(grant.owner, signal);
      if (offer === null || signal.aborted || !scope.currentGrant()) return false;
      const result = await workspace.readRelayPhoto(offer, (bytes, permit, image) => sendPhoto(offer, bytes, permit, image), signal);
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
    let running = false;
    let pendingWake = false;

    function schedule(delay: number) {
      window.clearTimeout(timer);
      timer = window.setTimeout(wake, delay);
    }

    function wake() {
      if (lifetime.signal.aborted) return;
      window.clearTimeout(timer);
      if (running) {
        pendingWake = true;
        return;
      }
      running = true;
      void pass().catch(() => false).then(handled => {
        running = false;
        if (lifetime.signal.aborted) return;
        const delay = pendingWake ? 0 : handled ? 150 : 7_000 + Math.random() * 2_000;
        pendingWake = false;
        schedule(delay);
      });
    }

    let subscription: { signal: AbortSignal; close: () => void } | undefined;
    function syncWakeChannel() {
      if (lifetime.signal.aborted || typeof EventSource === "undefined") return;
      const scope = workspace.captureDeliveryScope();
      const grant = scope?.currentGrant();
      if (subscription && scope?.signal === subscription.signal && grant) return;
      subscription?.close();
      subscription = undefined;
      if (!scope || !grant) return;

      const { signal } = scope;
      const { facilityId, studentId, deviceId } = grant.owner;
      const query = new URLSearchParams({ facilityId, studentId, deviceId });
      const events = new EventSource("/api/local-photos/device/events?" + query);
      const onWake = (event: MessageEvent) => {
        if (event.data === "ready" && scope.currentGrant()) wake();
      };
      let retryTimer: number;
      function retryClosedChannel() {
        // EventSource handles network reconnects. An HTTP rejection permanently closes that instance.
        if (events.readyState !== EventSource.CLOSED) return;
        window.clearTimeout(retryTimer);
        retryTimer = window.setTimeout(() => {
          if (lifetime.signal.aborted || !scope?.currentGrant()) return;
          close();
          subscription = undefined;
          syncWakeChannel();
        }, 7_000 + Math.random() * 2_000);
      }
      function close() {
        window.clearTimeout(retryTimer);
        events.close();
        events.removeEventListener("photo-request", onWake);
        events.removeEventListener("error", retryClosedChannel);
        signal.removeEventListener("abort", close);
      }
      events.addEventListener("photo-request", onWake);
      events.addEventListener("error", retryClosedChannel);
      signal.addEventListener("abort", close, { once: true });
      subscription = { signal, close };
    }

    const unsubscribe = workspace.subscribe(syncWakeChannel);
    syncWakeChannel();
    // Compatible with older servers, a disconnected event stream, and work waiting for an upload slot.
    schedule(Math.random() * 7_000);
    return () => {
      lifetime.abort();
      unsubscribe();
      subscription?.close();
      window.clearTimeout(timer);
    };
  }, [controller]);
}
