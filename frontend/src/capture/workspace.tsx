import { useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore, type FormEvent, type RefObject } from "react";
import type { OnObservation } from "./analysis-pipeline.ts";
import type { FindLocalPhotoResult } from "../../lib/capture/types.ts";
import type { AuthController } from "../auth/controller.ts";
import type { StudyWorkspaceController } from "../study/controller.ts";
import { CaptureWorkspaceController, type ResumeCaptureAfterRejectedEnd } from "./workspace-controller.ts";
import type { PhotoRetentionController } from "./retention-controller.ts";
import { useLocalPhotoRelay } from "./photo-relay.ts";
import "./workspace.css";

const issues: Readonly<Record<string, string>> = {
  settings_not_configured: "학습관의 촬영 설정이 아직 준비되지 않았습니다. 선생님에게 문의해 주세요.",
  unauthorized: "로그인 권한을 다시 확인해 주세요.", device_denied: "기기 연결을 다시 확인해 주세요.",
  permission_required: "사진을 저장할 폴더의 읽기·쓰기 권한이 필요합니다.", permission_denied: "카메라 권한을 허용한 뒤 다시 준비해 주세요.",
  unsupported: "이 브라우저에서 필요한 촬영·폴더 기능을 사용할 수 없습니다.",
  storage_full: "사진 폴더의 저장 공간을 확인해 주세요.", capacity_unknown: "사진 폴더의 여유 공간을 확인할 수 없습니다.",
  capacity_exceeded: "전송 대기열이 가득 찼습니다. 연결을 확인한 뒤 다시 전송해 주세요.",
  network_error: "인터넷 연결을 확인해 주세요.", timeout: "응답을 확인하지 못했습니다. 같은 요청을 다시 확인해 주세요.",
  csrf_rejected: "요청 권한을 다시 확인해 주세요.", invalid_response: "서버 응답을 확인하지 못했습니다.",
  cleanup_failed: "일부 지난 사진을 정리하지 못했습니다. 폴더 권한과 저장 공간을 확인해 주세요.",
  delivery_queue_failed: "전송 대기열에 기록을 저장하지 못했습니다. 저장 공간과 연결을 확인해 주세요.",
  model_unconfigured: "사진 판독 모델이 아직 설정되지 않았습니다. 사진과 촬영 기록은 남길 수 있습니다.",
  model_unavailable: "사진 판독을 준비하지 못했습니다. 촬영 준비를 다시 확인해 주세요.",
  model_error: "사진 판독 중 오류가 발생했습니다. 촬영 기록과 판독 실패를 구분해 남깁니다.",
  unsupported_input: "현재 사진을 판독할 수 없습니다.", resource_limit: "판독 시간이 초과됐거나 기기 자원이 부족합니다.", cancelled: "사진 판독이 중단됐습니다.",
  controlled_elsewhere: "다른 탭에서 촬영 중입니다.", stream_expired: "촬영 연결 시간이 지났습니다. 다시 준비해 주세요.",
  plan_policy_unavailable: "촬영 설정을 확인하지 못했습니다. 다시 시도해 주세요.",
  plan_journal_unavailable: "이 기기에서 촬영 기록 저장소를 열지 못했습니다.",
  plan_clock_unavailable: "촬영 시각을 확인하지 못했습니다. 촬영 연결을 다시 준비해 주세요.",
  plan_start_failed: "촬영 시작 기록을 저장하지 못해 촬영을 시작하지 않았습니다.",
  plan_stop_failed: "카메라는 꺼졌지만 촬영 중지 기록을 저장하지 못했습니다.",
  capture_late: "기기가 대기 상태여서 일부 사진을 촬영하지 못했습니다.",
  interval_storage_unavailable: "이 브라우저에서 학습 판독 기록 저장소를 준비하지 못했습니다.",
  interval_policy_unavailable: "학습 기록 동기화 정책을 확인하지 못했습니다. 다시 준비해 주세요.",
  store_unavailable: "학습 판독 기록을 기기에 저장하지 못했습니다. 저장 공간을 확인해 주세요.",
  store_corrupt: "기기에 저장된 학습 기록을 확인하지 못했습니다. 선생님에게 문의해 주세요.",
  schema_mismatch: "기기에 저장된 학습 기록의 버전을 확인하지 못했습니다.",
};
function CaptureControls({ controller, photoLookupKey, automatic }: {controller: CaptureWorkspaceController; photoLookupKey: string; automatic: boolean}) {
  const state = useSyncExternalStore(controller.subscribe, controller.getSnapshot, controller.getSnapshot);
  if (!state.visible) return null;
  const busy = state.renewingCapture || state.phase === "preparing" || state.planPolicy === "preparing";
  const planIssue = state.producer.issue?.startsWith("plan_") ? state.producer.issue : null;
  const issue = planIssue ?? state.issue ?? state.interval?.issue ?? state.protocol.issue ?? ((state.planPolicy === "uncertain" || state.planPolicy === "blocked") ? "plan_policy_unavailable" : null) ?? state.delivery.issue ?? state.producer.issue ?? state.analysis.issue;
  const running = state.producer.phase === "running" || state.producer.phase === "acquiring";
  if (automatic) {
    const status = state.producer.phase === "running" ? "촬영 중"
      : state.renewingCapture || state.phase === "preparing" || running ? "촬영 연결 준비 중" : "촬영 대기";
    const actionable = issue === "permission_denied" ? "브라우저 설정에서 카메라 권한을 허용해 주세요."
      : issue === "permission_required" ? "사진을 저장할 폴더의 접근 권한이 필요합니다."
      : issue === "settings_not_configured" || issue === "unsupported" ? issues[issue] : null;
    return <div className="capture-controls">
      <div className="capture-heading"><h2 id="student-capture-title">내 학습 사진</h2>
        <span className={state.producer.phase === "running" ? "capture-pill active" : "capture-pill"}>{status}</span></div>
      {actionable && <p className="capture-caption">{actionable}</p>}
      {state.cadenceMs !== null && <p className="capture-caption">촬영 간격 {state.cadenceMs / 1_000}초</p>}
      <p className="capture-caption">이 화면에서 저장한 사진 {state.localSaved}장</p>
    </div>;
  }
  return <div className="capture-controls">
    <div className="capture-heading"><div><span className="eyebrow">사진 기록</span><h2 id="student-capture-title">내 학습 사진</h2></div>
      <span className={state.producer.phase === "running" ? "capture-pill active" : "capture-pill"}>{state.renewingCapture ? "촬영 연결 갱신 중" : state.producer.phase === "running" ? "촬영 중" : running || state.phase === "preparing" ? "준비 중" : "촬영 대기"}</span></div>
    <p className="capture-note">{state.interval ? "사진은 선택한 폴더에, 상세 판독은 이 기기에 보관합니다. 15분마다 학습 구간 요약을 보내며 촬영 시작·종료는 바로 확인합니다." : "사진은 이 기기의 선택한 폴더에 저장합니다. 촬영 기록과 준비된 모델의 판독 결과를 자동 전송하며, 사진 참조를 이용해 저장 폴더에서 원본을 찾을 수 있습니다."}</p>
    <div className="capture-checks"><span>저장 폴더 <strong>{state.folder === "ready" ? "준비됨" : state.folder === "permission_required" ? "권한 필요" : state.folder === "choosing" ? "선택 중" : "선택 필요"}</strong></span>
      <span>카메라 <strong>{state.camera === "ready" ? "준비됨" : state.camera === "starting" ? "준비 중" : "준비 필요"}</strong></span>
      <span>촬영 연결 <strong>{state.protocol.phase === "ready" ? "준비됨" : state.protocol.phase === "uncertain" ? "확인 필요" : "준비 필요"}</strong></span>
      <span>사진 판독 <strong>{state.analysis.behavior.phase === "ready" ? "준비됨" : state.analysis.behavior.phase === "preparing" ? "준비 중" : "준비 필요"}</strong></span></div>
    {issue && !state.renewingCapture && <p className="capture-alert" role="alert">{issues[issue] ?? "촬영 또는 전송 상태를 확인하지 못했습니다. 연결·권한을 확인한 뒤 다시 시도해 주세요."}</p>}
    <div className="capture-actions">
      <button type="button" className="secondary-button" disabled={busy} onClick={() => void controller.prepare()}>{busy ? "준비 중…" : state.protocol.pendingStage || state.planPolicy === "uncertain" ? "같은 촬영 요청 확인" : "촬영 준비"}</button>
      <button type="button" className="secondary-button" disabled={state.phase !== "ready" || state.folder === "choosing"} onClick={() => void controller.chooseFolder()}>저장 폴더 선택</button>
      {state.folder === "permission_required" && <button type="button" className="secondary-button" onClick={() => void controller.grantFolderPermission()}>폴더 권한 허용</button>}
      <button type="button" className="secondary-button" disabled={state.phase !== "ready" || !state.canPrepareCamera} onClick={() => void controller.prepareCamera()}>카메라 준비</button>
      <button type="button" className="primary-button" disabled={state.renewingCapture || !state.canCapture || running} onClick={() => void controller.start()}>사진 촬영 시작</button>
      <button type="button" className="secondary-button" disabled={!running && !state.renewingCapture && state.camera === "idle"} onClick={() => controller.stop()}>촬영 중지</button>
    </div>
    {state.phase === "ready" && !state.canPrepareCamera && !state.renewingCapture && state.camera === "idle" &&
      <p className="capture-caption">학습 시작이나 재개가 확인되면 카메라를 준비할 수 있어요.</p>}
    {state.cadenceMs !== null && <p className="capture-caption">촬영 간격 {state.cadenceMs / 1_000}초 · 감독관 상태 전송 1분</p>}
    <p className="capture-caption" role="status">이 화면에서 저장한 사진 {state.localSaved}장 · 촬영 누락 {state.skipped}회{state.lastPhoto === "failed" ? " · 마지막 사진 저장 확인 필요" : ""}</p>
    <div className="capture-delivery"><span>확인 대기·전송 중 <strong>{state.delivery.queued}</strong></span><span>서버 확인 <strong>{state.delivery.acknowledged}</strong></span>
      <span>실패 <strong>{state.delivery.failed}</strong></span><span>확인 기한 종료 <strong>{state.delivery.expired}</strong></span>
      <button type="button" className="text-button" disabled={state.phase !== "ready"} onClick={() => void controller.flush()}>전송 다시 확인</button></div>
    <p className="capture-caption">이 화면에서 판독 결과를 저장한 기록 {state.analysis.analysisQueued}건. {state.interval ? "상세 판독은 이 기기에 두고 구간별 통계를 보냅니다." : "기존 다섯 관찰의 판독 결과를 촬영 기록과 구분해 보냅니다."} 새 집중 추정 모델은 아직 검증 중이며 점수를 표시하지 않습니다. 확인 기한이 끝난 기록도 서버에 이미 도착했을 수 있습니다.</p>
    {state.interval && <div aria-label="학습 구간 동기화">
      <p className="capture-caption" role="status">기기 상세 저장 {state.interval.detailSaved}건 · 판독 완료 저장 {state.interval.analysisSaved}건 · 구간 확인 대기 {state.interval.queued}개 · 서버 구간 확인 {state.interval.acknowledged}개 · 실패 {state.interval.failed}개 · 기한 종료 {state.interval.expired}개</p>
      <p className="capture-caption">기기 저장 보호 {({ checking: "확인 중", granted: "요청 승인", denied: "요청 미승인", unsupported: "지원 안 됨", failed: "확인 실패" } as const)[state.interval.storage.persistence]}
        {state.interval.storage.estimate === "available" ? ` · 브라우저 저장 사용량 ${Math.ceil(state.interval.storage.usageBytes! / 1024 / 1024)}MB / 할당량 ${Math.floor(state.interval.storage.quotaBytes! / 1024 / 1024)}MB` : state.interval.storage.estimate === "failed" ? " · 사용량 확인 실패" : " · 사용량 확인 미지원"}. 상세 판독은 최초 저장부터 7일간 보관합니다. 기기 데이터 삭제나 기기 유실은 복구하지 못할 수 있습니다.</p>
      <p className="capture-caption">마지막 구간 수신 {state.interval.latestBatchReceiptAt ?? "확인 전"} · 최근 상태 수신 {state.interval.latestRecentReceiptAt ?? "확인 전"}</p>
    </div>}
    {state.phase === "ready" && <LocalPhotoLookup key={photoLookupKey} controller={controller}/>}
    <p className="capture-caption">원본은 7일이 지난 뒤 로그인한 학생의 기기가 확인되거나 화면으로 돌아올 때 정리합니다. 앱이 닫혀 있거나 폴더 권한이 없으면 삭제가 미뤄집니다.</p>
  </div>;
}
function LocalPhotoLookup({ controller }: { controller: CaptureWorkspaceController }) {
  const [reference, setReference] = useState("");
  const [pending, setPending] = useState(false);
  const [result, setResult] = useState<FindLocalPhotoResult>();
  async function find(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setPending(true);
    setResult(undefined);
    try {
      setResult(await controller.findLocalPhoto(reference.trim()));
    } finally {
      setPending(false);
    }
  }
  return <details>
    <summary>이 기기의 근거 사진 찾기</summary>
    <form onSubmit={event => void find(event)}>
      <label>사진 참조 ID <input value={reference} onChange={event => {
        setReference(event.target.value);
        setResult(undefined);
      }} required disabled={pending} maxLength={128} autoComplete="off" /></label>
      <button type="submit" disabled={pending}>{pending ? "확인 중…" : "사진 찾기"}</button>
    </form>
    {result && <p role="status">{result.status === "found"
      ? <>저장 폴더에서 이 파일을 여세요. <code>{result.fileName}</code></>
      : result.reason === "permission_required" ? "저장 폴더 권한을 확인해 주세요."
        : result.reason === "expired" ? "사진 보관 기간이 지났습니다."
          : "이 기기에서 해당 사진을 찾을 수 없습니다."}</p>}
  </details>;
}
function PhotoRetentionStatus({ controller }: {controller: PhotoRetentionController}) {
  const state = useSyncExternalStore(controller.subscribe, controller.getSnapshot, controller.getSnapshot);
  const message = state.issue === "permission_required" ? "지난 사진을 정리하려면 저장 폴더 권한이 필요합니다. 촬영 준비에서 폴더 권한을 확인해 주세요."
    : state.issue === "unsupported" ? "이 브라우저에서는 사진 폴더 정리를 지원하지 않습니다."
    : state.issue ? "일부 지난 사진을 정리하지 못했습니다. 폴더 상태를 확인하고 다시 시도해 주세요." : null;
  return <div className="capture-retention" aria-label="지난 사진 자동 정리">
    <p className="capture-caption" role="status">{state.phase === "cleaning" ? "보관 기한이 지난 사진을 정리하고 있습니다."
      : state.phase === "ready" ? `지난 사진 ${state.deleted}장 정리${state.skipped ? ` · 다음 확인 필요 ${state.skipped}장` : ""}`
      : "로그인한 학생의 기기가 확인되면 보관 기한이 지난 사진을 자동 정리합니다."}</p>
    {message && <p className="capture-alert" role="alert">{message}</p>}
    <button type="button" className="text-button" disabled={state.phase === "cleaning" || state.phase === "unavailable" || state.phase === "destroyed"} onClick={() => void controller.run()}>지난 사진 정리 다시 확인</button>
  </div>;
}
export function StudentCaptureWorkspace({ auth, study, retention, onObservation, stopBeforeEnd, prepareStudyStart, onStudyStartReady }: {auth: AuthController; study: StudyWorkspaceController; retention: PhotoRetentionController;
  /** SPEC-018-WI-05: 판독 저장 알림(선택). 바뀌어도 촬영 컨트롤러를 다시 만들지 않는다. */
  onObservation?: OnObservation; stopBeforeEnd?: RefObject<(() => Promise<ResumeCaptureAfterRejectedEnd | null>) | null>;
  prepareStudyStart?: RefObject<(() => Promise<boolean>) | null>; onStudyStartReady?: (ready: boolean) => void}) {
  const observe = useRef(onObservation); observe.current = onObservation;
  const video = useRef<HTMLVideoElement>(null);
  const [controller, setController] = useState<CaptureWorkspaceController | null>(null);
  useLocalPhotoRelay(controller);
  const host = useSyncExternalStore(study.subscribe, study.getSnapshot, study.getSnapshot);
  const session = useSyncExternalStore(auth.subscribe, auth.getSnapshot, auth.getSnapshot);
  useEffect(() => {
    if (!video.current) return;
    const owned = new CaptureWorkspaceController({ auth, study, video: video.current,
      requirePlanPolicy: import.meta.env?.VITE_CAPTURE_PLAN_POLICY_REQUIRED === "true",
      intervalSync: true,
      automaticCapture: !!prepareStudyStart,
      deliverPlanEvents: import.meta.env?.VITE_CAPTURE_PLAN_EVENT_DELIVERY === "true",
      onObservation: (envelope, capture) => observe.current?.(envelope, capture) });
    const unbindCleanup = retention.bindOfflineCleanup(() => owned.cleanupOfflinePhotos());
    setController(owned);
    return () => { unbindCleanup(); owned.destroy(); };
  }, [auth, study, retention, prepareStudyStart]);
  const visible = session.phase === "signed_in" && host.memberships.some(m => m.role === "student");
  useLayoutEffect(() => {
    if (!controller || !stopBeforeEnd) return;
    stopBeforeEnd.current = () => controller.stopBeforeSessionEnd();
    return () => { stopBeforeEnd.current = null; };
  }, [controller, stopBeforeEnd]);
  useLayoutEffect(() => {
    if (!controller || !prepareStudyStart) return;
    prepareStudyStart.current = () => controller.prepareStudyStart();
    const update = () => onStudyStartReady?.(controller.isStudyStartReady());
    update();
    const unsubscribe = controller.subscribe(update);
    return () => { unsubscribe(); prepareStudyStart.current = null; };
  }, [controller, prepareStudyStart, onStudyStartReady]);
  return <section className="student-capture-workspace" aria-labelledby="student-capture-title" hidden={!visible}>
    <video ref={video} autoPlay muted playsInline className="capture-preview" aria-label="카메라 미리보기" />
    {!prepareStudyStart && <PhotoRetentionStatus controller={retention} />}
    {controller && <CaptureControls controller={controller} automatic={!!prepareStudyStart} photoLookupKey={JSON.stringify([session.session?.accountId, session.session?.authenticatedAt, host.selectedMembershipId, host.connection?.deviceId])} />}
  </section>;
}
