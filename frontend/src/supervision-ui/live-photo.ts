import { useEffect, useRef, useState } from "react";
import { photoIssue } from "../photo-relay/RemotePhotoButton";
import { cancelPhoto, createPhotoTicket, receivePhoto } from "../photo-relay/transport";
import { ApiRequestError } from "../ui/http";

const refreshMs = 20_000;
const maxPhotoAgeMs = 60_000;
type Image = { url: string; capturedAt: string };
type Preview = { image?: Image; pending: boolean; issue?: string };
const idle: Preview = { pending: false };

export function useLiveStudentPhoto(facilityId: string | null, studentId: string | null) {
  const key = facilityId && studentId ? JSON.stringify([facilityId, studentId]) : null;
  const [current, setCurrent] = useState<{ key: string; value: Preview }>();
  const manual = useRef<(() => void) | null>(null);

  useEffect(() => {
    if (key === null || facilityId === null || studentId === null) return;
    const target = { kind: "live" as const, facilityId, studentId };
    const lifetime = new AbortController();
    let timer: number;
    let expiry: number;
    let image: Image | undefined;
    let pending = false;
    let requestId: string | undefined;
    const publish = (issue?: string) => setCurrent({ key, value: { pending, image, issue } });
    function removeImage() {
      window.clearTimeout(expiry);
      if (image) URL.revokeObjectURL(image.url);
      image = undefined;
    }
    function expireImage() {
      if (!image || Date.now() - Date.parse(image.capturedAt) < maxPhotoAgeMs) return;
      removeImage();
      publish();
    }
    function onVisible() {
      if (!document.hidden) expireImage();
    }

    async function load(force = false) {
      if (pending || lifetime.signal.aborted) return;
      window.clearTimeout(timer);
      if (document.hidden && !force) { timer = window.setTimeout(() => void load(), refreshMs); return; }
      const started = Date.now();
      expireImage();
      pending = true;
      publish();
      let issue: string | undefined;
      try {
        const selection = !force && image ? { ...target, after: image.capturedAt } : target;
        const ticket = await createPhotoTicket(selection, lifetime.signal);
        if (lifetime.signal.aborted) { void cancelPhoto(ticket.requestId); return; }
        requestId = ticket.requestId;
        const next = await receivePhoto(ticket.requestId, lifetime.signal);
        requestId = undefined;
        if (lifetime.signal.aborted || next.capturedAt === null || next.capturedAt === image?.capturedAt) return;
        const remaining = maxPhotoAgeMs - (Date.now() - Date.parse(next.capturedAt));
        if (remaining <= 0) return;
        removeImage();
        image = { url: URL.createObjectURL(next.blob), capturedAt: next.capturedAt };
        expiry = window.setTimeout(expireImage, remaining);
      } catch (error) {
        if (lifetime.signal.aborted) return;
        expireImage();
        const code = error instanceof ApiRequestError ? error.code : "";
        if (code === "forbidden" || code === "unauthenticated") removeImage();
        if (!image || force || code !== "not_found") issue = photoIssue(error);
      } finally {
        if (requestId) { void cancelPhoto(requestId); requestId = undefined; }
        if (!lifetime.signal.aborted) {
          pending = false;
          publish(issue);
          const delay = issue ? refreshMs : Math.max(0, started + refreshMs - Date.now());
          timer = window.setTimeout(() => void load(), delay);
        }
      }
    }

    document.addEventListener("visibilitychange", onVisible);
    manual.current = () => void load(true);
    void load();
    return () => {
      lifetime.abort();
      manual.current = null;
      window.clearTimeout(timer);
      if (requestId) { void cancelPhoto(requestId); requestId = undefined; }
      document.removeEventListener("visibilitychange", onVisible);
      removeImage();
    };
  }, [facilityId, key, studentId]);

  const value = current?.key === key ? current.value : idle;
  return { ...value, request: () => manual.current?.() };
}

export type LiveStudentPhoto = ReturnType<typeof useLiveStudentPhoto>;
