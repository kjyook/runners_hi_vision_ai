"use client";

import type { EvidenceImage as EvidenceImageView } from "@runners-high/contracts";
import { useEffect, useState } from "react";
import type { SupervisorApi } from "../../lib/supervisor/api";
import { formatKstTime } from "../../lib/supervisor/format";
import { EVIDENCE_LABEL } from "../../lib/supervisor/labels";
import styles from "./supervisor.module.css";

type LoadState = { kind: "loading" } | { kind: "ready"; url: string } | { kind: "missing" } | { kind: "error" };

/**
 * 권한 검증 API 에서 받은 이미지를 object URL 로만 표시한다(공개 URL 노출 없음).
 * 원본이 없거나 접근에 실패해도 화면은 정상 동작한다.
 */
export function AuthImage({ api, url, alt, caption }: { api: SupervisorApi; url: string; alt: string; caption: string }) {
  const [state, setState] = useState<LoadState>({ kind: "loading" });

  useEffect(() => {
    const controller = new AbortController();
    let objectUrl: string | null = null;
    setState({ kind: "loading" });
    api.image(url, controller.signal)
      .then((blob) => {
        if (controller.signal.aborted) return;
        if (!blob) {
          setState({ kind: "missing" });
          return;
        }
        objectUrl = URL.createObjectURL(blob);
        setState({ kind: "ready", url: objectUrl });
      })
      .catch(() => {
        if (!controller.signal.aborted) setState({ kind: "error" });
      });
    return () => {
      controller.abort();
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [api, url]);

  return (
    <figure className={styles.image}>
      <div className={styles.imageBox}>
        {state.kind === "ready" ? (
          // 인증된 blob URL 이므로 next/image 최적화를 쓰지 않는다.
          <img src={state.url} alt={alt} />
        ) : state.kind === "loading" ? (
          <span>불러오는 중…</span>
        ) : state.kind === "missing" ? (
          <span>원본 이미지 없음</span>
        ) : (
          <span>이미지를 불러오지 못했습니다</span>
        )}
      </div>
      <figcaption>{caption}</figcaption>
    </figure>
  );
}

export function EvidenceImage({ api, image, studentName }: { api: SupervisorApi; image: EvidenceImageView; studentName: string }) {
  const label = `${EVIDENCE_LABEL[image.selectionType]} ${formatKstTime(image.capturedAt)}`;
  return <AuthImage api={api} url={image.url} alt={`${studentName} 근거 이미지: ${label}`} caption={label} />;
}
