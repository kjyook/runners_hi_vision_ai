import type { LocalPhotoRelaySource } from "@runners-high/contracts";
import { useEffect, useRef, useState } from "react";
import { ApiRequestError } from "../ui/http.ts";
import { cancelPhoto, createPhotoTicket, receivePhoto } from "./transport.ts";

const issueText: Readonly<Record<string, string>> = {
  device_unavailable: "학생 촬영 단말에 연결되지 않았습니다. 학생 기기의 학습하기 화면과 인터넷 연결을 확인해 주세요.",
  permission_required: "학생 촬영 단말에서 저장 폴더 접근 권한을 허용해야 합니다.",
  not_found: "이 참조의 사진을 찾지 못했습니다.",
  expired: "이 사진의 보관 기간이 지났습니다.",
  forbidden: "이 사진을 열람할 권한이 없습니다.",
  unauthenticated: "다시 로그인해 주세요.",
  cancelled: "사진 요청이 취소되었습니다.",
  busy: "다른 사진 요청이 진행 중입니다. 잠시 후 다시 시도해 주세요.",
};

function release(active: PhotoOpen | null) {
  if (!active) return;
  active.controller.abort();
  if (active.requestId) void cancelPhoto(active.requestId);
  if (active.objectUrl) URL.revokeObjectURL(active.objectUrl);
  window.clearTimeout(active.timer);
}
interface PhotoOpen {
  controller: AbortController;
  requestId?: string;
  objectUrl?: string;
  timer?: number;
}

function PhotoView({ source, evidenceId }: { source: LocalPhotoRelaySource; evidenceId: string }) {
  const [state, setState] = useState<{ pending?: true; url?: string; error?: string }>({});
  const active = useRef<PhotoOpen | null>(null);
  useEffect(() => () => { release(active.current); active.current = null; }, []);

  function close() {
    release(active.current);
    active.current = null;
    setState({});
  }
  async function open() {
    const current: PhotoOpen = { controller: new AbortController() };
    release(active.current);
    active.current = current;
    setState({ pending: true });
    try {
      const { requestId } = await createPhotoTicket(source, evidenceId, current.controller.signal);
      if (current.controller.signal.aborted) { void cancelPhoto(requestId); return; }
      current.requestId = requestId;
      const photo = await receivePhoto(requestId, current.controller.signal);
      if (current.controller.signal.aborted) return;
      current.requestId = undefined;
      current.objectUrl = URL.createObjectURL(photo);
      current.timer = window.setTimeout(close, 35_000);
      setState({ url: current.objectUrl });
    } catch (e) {
      if (current.controller.signal.aborted) return;
      release(current);
      active.current = null;
      const code = e instanceof ApiRequestError ? e.code : "";
      setState({ error: issueText[code] ?? "사진을 열 수 없습니다. 잠시 후 다시 시도해 주세요." });
    }
  }
  return <div>
    {state.url ? <>
      <button type="button" className="text-button" onClick={close}>사진 닫기</button>
      <div><img src={state.url} alt="학생 촬영 단말의 선택한 근거 사진" style={{ maxWidth: "100%", maxHeight: "60vh" }} /></div>
    </> : state.pending ? <>
      <span role="status">학생 촬영 단말에 사진을 요청하는 중입니다.</span>{" "}
      <button type="button" className="text-button" onClick={close}>요청 취소</button>
    </> : <>
      <button type="button" className="text-button" onClick={() => void open()}>사진 열기</button>
      {state.error && <p role="status">{state.error}</p>}
    </>}
  </div>;
}

export function RemotePhotoButton(props: { source: LocalPhotoRelaySource; evidenceId: string }) {
  return <PhotoView key={JSON.stringify([props.source, props.evidenceId])} {...props} />;
}
