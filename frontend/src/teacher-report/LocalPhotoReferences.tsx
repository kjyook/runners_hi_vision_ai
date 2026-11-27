import type { LocalPhotoRelaySource } from "@runners-high/contracts";
import { RemotePhotoButton } from "../photo-relay/RemotePhotoButton.tsx";
import type { LocalPhotoReference } from "./local-photo-references.ts";

const reasonText = {
  absence_observed: "자리비움 관찰",
  phone_interaction_observed: "휴대전화 상호작용",
  desk_resting_observed: "엎드린 모습",
};
const formatTime = new Intl.DateTimeFormat("ko-KR", {
  dateStyle: "medium", timeStyle: "medium", timeZone: "Asia/Seoul",
});

export function LocalPhotoReferences({ references, source }: { references: readonly LocalPhotoReference[]; source?: LocalPhotoRelaySource }) {
  if (references.length === 0) return <p>선정된 사진 참조가 없습니다.</p>;
  return <>
    <p>원본은 학생 촬영 단말에 보관됩니다. {source ? "단말의 학생 앱이 연결되어 있으면 사진을 열 수 있습니다." : "해당 단말의 사진 찾기에 아래 참조 ID를 입력하세요."}</p>
    <ol>{references.map(({ evidenceId, capturedAt, reason }) =>
      <li key={evidenceId}>
        {capturedAt && <time dateTime={capturedAt}>{formatTime.format(new Date(capturedAt))}</time>}
        {reason && <> · {reasonText[reason]}</>}{" "}
        <span>참조 ID <code>{evidenceId}</code></span>
        {source && <RemotePhotoButton source={source} evidenceId={evidenceId} />}
      </li>)}</ol>
  </>;
}
