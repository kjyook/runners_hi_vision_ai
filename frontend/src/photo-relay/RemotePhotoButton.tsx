import type { LocalPhotoRelayRequest, LocalPhotoRelaySource } from "@runners-high/contracts";
import { useEffect, useRef, useState } from "react";
import { ApiRequestError } from "../ui/http.ts";
import { cancelPhoto, createPhotoTicket, receivePhoto } from "./transport.ts";

const issueText: Readonly<Record<string, string>> = {
  device_unavailable: "학생 촬영 단말에 연결되지 않았습니다. 학생 기기의 학습하기 화면과 인터넷 연결을 확인해 주세요.",
  permission_required: "학생 촬영 단말에서 저장 폴더 접근 권한을 허용해야 합니다.",
  not_found: "선택한 사진을 단말에서 찾지 못했습니다.",
  expired: "이 사진의 보관 기간이 지났습니다.",
  forbidden: "이 사진을 열람할 권한이 없습니다.",
  unauthenticated: "다시 로그인해 주세요.",
  cancelled: "사진 요청이 취소되었습니다.",
  busy: "다른 사진 요청이 진행 중입니다. 잠시 후 다시 시도해 주세요.",
};

function photoIssue(error: unknown): string {
  const code = error instanceof ApiRequestError ? error.code : "";
  return issueText[code] ?? "사진을 열 수 없습니다. 잠시 후 다시 시도해 주세요.";
}

function release(active: PhotoOpen | null) {
  if (!active) return;
  active.controller.abort();
  if (active.requestId) void cancelPhoto(active.requestId);
  if (active.objectUrl) URL.revokeObjectURL(active.objectUrl);
  window.clearTimeout(active.timer);
}
interface PhotoOpen {
  controller: AbortController;
  selectionKey: string;
  requestId?: string;
  objectUrl?: string;
  timer?: number;
}

type AlertPhotoSource = Extract<LocalPhotoRelaySource, { kind: "alert" }>;

type PhotoState = { pending?: true; url?: string; capturedAt?: string | null; error?: string };

export function useRemotePhoto() {
  const [state, setState] = useState<PhotoState>({});
  const active = useRef<PhotoOpen | null>(null);
  useEffect(() => () => { release(active.current); active.current = null; }, []);

  function close() {
    release(active.current);
    active.current = null;
    setState({});
  }
  async function open(selection: LocalPhotoRelayRequest) {
    const selectionKey = JSON.stringify(selection);
    if (active.current?.selectionKey === selectionKey) return;
    const current: PhotoOpen = { controller: new AbortController(), selectionKey };
    release(active.current);
    active.current = current;
    setState({ pending: true });
    try {
      const { requestId } = await createPhotoTicket(selection, current.controller.signal);
      if (current.controller.signal.aborted) { void cancelPhoto(requestId); return; }
      current.requestId = requestId;
      const photo = await receivePhoto(requestId, current.controller.signal);
      if (current.controller.signal.aborted) return;
      current.requestId = undefined;
      current.objectUrl = URL.createObjectURL(photo.blob);
      current.timer = window.setTimeout(close, 35_000);
      setState({ url: current.objectUrl, capturedAt: photo.capturedAt });
    } catch (e) {
      if (current.controller.signal.aborted) return;
      release(current);
      active.current = null;
      setState({ error: photoIssue(e) });
    }
  }
  return { state, open, close };
}

export function RemotePhotoPreview({ state, close, open, label = "사진 열기" }: {
  state: PhotoState; close: () => void; open: () => void; label?: string;
}) {
  return <div>
    {state.url ? <>
      <button type="button" className="text-button" onClick={close}>사진 닫기</button>
      <div><img src={state.url} alt="학생 촬영 단말의 선택한 근거 사진" style={{ maxWidth: "100%", maxHeight: "60vh" }} /></div>
      {state.capturedAt && <p>촬영 시각 <time dateTime={state.capturedAt}>
        {new Date(state.capturedAt).toLocaleTimeString("ko-KR", { timeZone: "Asia/Seoul", hour12: false })}
      </time></p>}
    </> : state.pending ? <>
      <span role="status">사진 요청을 처리하고 있습니다.</span>{" "}
      <button type="button" className="text-button" onClick={close}>요청 취소</button>
    </> : <>
      <button type="button" className="text-button" onClick={open}>{state.error ? "사진 다시 요청" : label}</button>
      {state.error && <p role="status">{state.error}</p>}
    </>}
  </div>;
}

function PhotoView({ selection }: { selection: AlertPhotoSource & { evidenceId: string } }) {
  const { state, open, close } = useRemotePhoto();
  return <RemotePhotoPreview state={state} close={close} open={() => void open(selection)}/>;
}

export function RemotePhotoButton({ source, evidenceId }: { source: AlertPhotoSource; evidenceId: string }) {
  const selection = { ...source, evidenceId };
  return <PhotoView key={JSON.stringify(selection)} selection={selection}/>;
}
