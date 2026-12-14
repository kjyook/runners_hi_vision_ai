import { useLayoutEffect, useState } from "react";
import type { EvidenceAvailability, EvidenceResponse, StudentTarget, TeacherReportSource } from "./contract.ts";

type ImageState = { status: "ready"; url: string }
  | { status: "loading" | Exclude<EvidenceResponse["status"], "available" | "forbidden"> };

export function EvidenceImage({ target, photo, readEvidence, deny }: {
  target: StudentTarget;
  photo: EvidenceAvailability;
  readEvidence: NonNullable<TeacherReportSource["readEvidence"]>;
  deny: (target: StudentTarget) => void;
}) {
  const [image, setImage] = useState<ImageState>({ status: "loading" });
  useLayoutEffect(() => {
    const abort = new AbortController();
    let url: string | undefined;
    void readEvidence(target, photo, abort.signal).then((result) => {
      if (abort.signal.aborted) return;
      if (result.status === "forbidden") deny(target);
      else if (result.status === "available") {
        url = URL.createObjectURL(result.blob);
        setImage({ status: "ready", url });
      } else setImage({ status: result.status });
    }).catch(() => {
      if (!abort.signal.aborted) setImage({ status: "retryable_error" });
    });
    return () => {
      abort.abort();
      if (url) URL.revokeObjectURL(url);
    };
  }, [target, photo, readEvidence, deny]);

  if (image.status === "ready") {
    return <img className="teacher-report-evidence-image" src={image.url} alt="선정 근거 원본"
      onError={() => { URL.revokeObjectURL(image.url); setImage({ status: "retryable_error" }); }} />;
  }
  if (image.status === "loading") return <p role="status">선정 사진을 불러오는 중입니다.</p>;
  return <p role="status">{image.status === "expired" ? "선정 사진의 보관 기간이 지났거나 원본을 사용할 수 없습니다."
    : image.status === "unavailable" ? "선정 사진을 열람할 수 없습니다." : "선정 사진을 불러오지 못했습니다."}</p>;
}
