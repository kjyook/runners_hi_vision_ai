import { useLayoutEffect, useMemo, useSyncExternalStore } from "react";
import { canonicalStudyInterval, type TeacherIntervalEvidenceTarget } from "@runners-high/contracts";
import type { IntervalEvidenceSource } from "./source.ts";
import { SelectedIntervalEvidenceController } from "./controller.ts";

const format = new Intl.DateTimeFormat("ko-KR", { timeZone: "Asia/Seoul", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false });
const labels = { loading: "선정 사진을 불러오는 중입니다.", expired: "사진 보관 기간이 지났습니다.", unavailable: "선정 사진 원본을 사용할 수 없습니다.", retryable_error: "사진을 불러오지 못했습니다. 다시 조회해 주세요." };
/** Unmounting this component disposes every request, timer and object URL for the old reader/target. */
export function SelectedIntervalEvidence<Target extends TeacherIntervalEvidenceTarget>({ source, target, callerIdentity, deny }: {
  source: IntervalEvidenceSource<Target>; target: Target; callerIdentity: string; deny: () => void;
}) {
  const targetKey = canonicalStudyInterval(target);
  const controller = useMemo(() => new SelectedIntervalEvidenceController(source, deny), [source, deny]);
  const state = useSyncExternalStore(controller.subscribe, controller.snapshot, controller.snapshot);
  useLayoutEffect(() => { void controller.open(target, callerIdentity); return controller.close; }, [controller, targetKey, callerIdentity, target]);
  if (state.status === "idle" || state.status === "loading") return <p role="status">{labels.loading}</p>;
  if (state.status === "empty") return <p>현재 서버에서 조회할 수 있는 선정 사진이 없습니다. 사진 도착이나 만료는 저장된 보고·통계를 바꾸지 않습니다.</p>;
  if (state.status !== "available") return <><p role="status">{state.status === "forbidden" || state.status === "scope_changed" ? "현재 사진 열람 권한을 다시 확인해 주세요."
    : state.status === "expired" ? labels.expired : state.status === "unavailable" ? labels.unavailable : labels.retryable_error}</p>
    {state.status === "retryable_error" && <button type="button" onClick={() => void controller.open(target, callerIdentity)}>사진 상태 다시 조회</button>}</>;
  return <><ul aria-label="서버 수신 선정 사진">{state.images.map(image => <li key={image.ref.assetId}>
    <figure>{image.status === "ready" ? <img className="teacher-report-evidence-image" src={image.url} alt="선정된 관찰 근거 사진" onError={() => controller.imageFailed(image.ref, image.url)}/>
      : <p role="status">{labels[image.status]}</p>}
      <figcaption>촬영 <time dateTime={image.ref.capturedAt}>{format.format(Date.parse(image.ref.capturedAt))}</time> · 보관 만료 <time dateTime={image.ref.expiresAt}>{format.format(Date.parse(image.ref.expiresAt))}</time></figcaption>
    </figure>
  </li>)}</ul>
    {state.images.some(image => image.status === "retryable_error") && <button type="button" onClick={() => void controller.open(target, callerIdentity)}>사진 상태 다시 조회</button>}</>;
}
