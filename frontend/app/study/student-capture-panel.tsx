"use client";

import { useEffect, useRef, useState, useSyncExternalStore } from "react";
import type { EvidenceFetchRequest } from "@runners-high/contracts";
import type { StudentStudyController } from "../../lib/study/controller";
import { createBrowserCamera, type BrowserCamera } from "../../lib/capture/browser-camera";
import { createBrowserCaptureLocks } from "../../lib/capture/browser-locks";
import { createLocalPhotoStore } from "../../lib/capture/photo-store";
import { browserCaptureTimer, StudyCaptureProducer, type CaptureProducerState } from "../../lib/capture/scheduler";
import { createPhotoMaintenance, onPhotoPageReturn, type PhotoMaintenance } from "../../lib/capture/maintenance";
import { sameBinding, sameOwner } from "../../lib/capture/policy";
import type {
  CaptureOwner, CapturePolicy, CaptureProducerEvent, CaptureSessionBinding, CaptureStoragePolicy,
  LocalPhotoIndex, PhotoDirectoryHandle, ProducedCapture,
} from "../../lib/capture/types";
import styles from "./capture.module.css";

export interface StudentCapturePanelProps {
  readonly controller: StudentStudyController;
  readonly index: LocalPhotoIndex;
  readonly policy: CapturePolicy;
  readonly storagePolicy: CaptureStoragePolicy;
  readonly cameraConfig: { readonly width: number; readonly height: number; readonly jpegQuality: number };
  readonly initialFolderId?: string;
  readonly onFolderSelected: (folderId: string) => void;
  readonly onCapture: (capture: ProducedCapture, signal: AbortSignal) => Promise<void>;
  readonly onEvent: (event: CaptureProducerEvent) => void;
  readonly authorizeEvidenceRequest: (request: EvidenceFetchRequest) => Promise<boolean>;
}
const idle: CaptureProducerState = { phase: "idle", streamId: null, issue: null, inFlight: false };
const cameraIssues: Record<string, string> = {
  permission_denied: "카메라 사용을 허용해 주세요.", device_missing: "사용할 수 있는 카메라가 없습니다.",
  device_busy: "카메라를 다른 앱에서 사용 중입니다.", unsupported: "이 브라우저에서는 촬영을 지원하지 않습니다.",
  cancelled: "카메라 준비를 취소했습니다.", interrupted: "카메라 연결이 중단됐습니다.",
  not_ready: "카메라가 준비되지 않았습니다. 카메라를 다시 준비해 주세요.",
  invalid_input: "카메라 설정을 확인해 주세요.",
};
const producerIssues: Record<string, string> = {
  camera_timeout: "카메라 응답을 기다리다 촬영이 중단됐습니다. 카메라를 다시 준비해 주세요.",
  processing_timeout: "사진 처리가 지연되어 촬영이 중단됐습니다.",
  controlled_elsewhere: "다른 탭에서 촬영하고 있습니다.",
  session_changed: "학습 상태가 바뀌어 촬영을 중단했습니다.",
};
const describeProducerIssue = (issue: string) => issue.startsWith("camera_")
  ? cameraIssues[issue.slice("camera_".length)] ?? producerIssues[issue]
    ?? "카메라 오류로 촬영이 중단됐습니다. 카메라를 다시 준비해 주세요."
  : producerIssues[issue] ?? "촬영이 중단됐습니다. 학습 상태와 카메라를 확인한 뒤 다시 시작해 주세요.";

function photoOwner(controller: StudentStudyController): CaptureOwner | null {
  const s = controller.getSnapshot();
  return s.query && !["signed_out", "unauthorized", "destroyed"].includes(s.phase)
    ? { facilityId: s.query.facilityId, studentId: s.query.studentId, deviceId: s.query.deviceId } : null;
}

/** Authenticated host supplies policies, the durable index and downstream analysis/delivery adapters. */
export function StudentCapturePanel(props: StudentCapturePanelProps) {
  const { controller, index, policy, storagePolicy, cameraConfig, initialFolderId,
    onFolderSelected, onCapture, onEvent, authorizeEvidenceRequest } = props;
  const callbacks = useRef({ onCapture, onEvent, authorizeEvidenceRequest });
  useEffect(() => { callbacks.current = { onCapture, onEvent, authorizeEvidenceRequest }; },
    [onCapture, onEvent, authorizeEvidenceRequest]);
  const session = useSyncExternalStore(controller.subscribe, controller.getSnapshot, controller.getSnapshot);
  const video = useRef<HTMLVideoElement>(null);
  const runtime = useRef<{ camera: BrowserCamera; producer: StudyCaptureProducer; binding: CaptureSessionBinding | null } | null>(null);
  const lifetime = useRef<AbortController | null>(null);
  const folderAttempt = useRef(0);
  const cameraAttempt = useRef(0);
  const selectedFolder = useRef<{ index: LocalPhotoIndex; owner: CaptureOwner; folderId: string } | null>(null);
  const [folderId, setFolderId] = useState<string | null>(null);
  const [folderReady, setFolderReady] = useState(false);
  const [cameraReady, setCameraReady] = useState(false);
  const [preparing, setPreparing] = useState(false);
  const [state, setState] = useState<CaptureProducerState>(idle);
  const [message, setMessage] = useState<string | null>(null);
  const owner = () => photoOwner(controller);

  useEffect(() => {
    if (!video.current) return;
    const abort = new AbortController(); lifetime.current = abort;
    let current = true;
    // A replacement runtime owns new resources. Readiness from its predecessor is invalid.
    cameraAttempt.current++;
    setCameraReady(false); setPreparing(false); setState(idle); setMessage(null); setFolderReady(false);
    const currentOwner = () => photoOwner(controller);
    let previousOwner = currentOwner();
    const camera = createBrowserCamera({ video: video.current, mimeType: policy.mimeType, ...cameraConfig });
    const locks = createBrowserCaptureLocks();
    const store = createLocalPhotoStore({ index, locks, clock: { now: () => Date.now() },
      currentOwner, authorizeRequest: (request) => callbacks.current.authorizeEvidenceRequest(request), freeBytes: async () => null });
    const producer = new StudyCaptureProducer({ camera, store, locks, clock: { now: () => Date.now() },
      timer: browserCaptureTimer, currentBinding: controller.captureBinding.bind(controller),
      nextId: () => crypto.randomUUID(), consume: async (capture, signal) => {
        if (current && capture.local.status === "failed") {
          const descriptions: Record<string, string> = {
            storage_full: "저장 공간이 부족해 사진을 저장하지 못했습니다.",
            permission_required: "저장 폴더 접근 권한을 확인해 주세요.",
            capacity_unknown: "저장 공간의 여유를 확인할 수 없어 사진 저장을 멈췄습니다.",
          };
          setMessage(descriptions[capture.local.reason] ?? "사진을 저장하지 못했습니다. 분석 결과와 사진 저장 상태는 별도로 기록됩니다.");
        }
        await callbacks.current.onCapture(capture, signal);
      }, onEvent: (event) => callbacks.current.onEvent(event) });
    const active = { camera, producer, binding: null as CaptureSessionBinding | null }; runtime.current = active;
    const unsubscribe = producer.subscribe(() => {
      if (!current) return;
      setState(producer.getSnapshot());
      if (producer.getSnapshot().phase === "stopped" || producer.getSnapshot().phase === "error") setCameraReady(false);
    });
    const syncCamera = () => {
      if (!current) return;
      const cameraState = camera.getState();
      setCameraReady(cameraState.status === "ready");
      setPreparing(cameraState.status === "starting");
      if (cameraState.status === "interrupted" || cameraState.status === "error") {
        const reason = cameraState.failure ?? "not_ready";
        setMessage(cameraIssues[reason] ?? "카메라를 준비하지 못했습니다. 다시 시도해 주세요.");
        producer.stop(`camera_${reason}`);
      }
    };
    const unwatchCamera = camera.subscribe(syncCamera);
    const stop = () => {
      cameraAttempt.current++;
      producer.stop("interrupted"); camera.stop();
      if (current) { setCameraReady(false); setPreparing(false); }
    };
    const unbind = controller.subscribe(() => {
      const nextOwner = currentOwner();
      if (!sameOwner(previousOwner, nextOwner)) {
        folderAttempt.current++;
        selectedFolder.current = null;
        stop(); if (current) { setFolderId(null); setFolderReady(false); }
      }
      previousOwner = nextOwner;
      if (active.binding && !sameBinding(active.binding, controller.captureBinding())) stop();
    });
    const visibility = () => { if (document.visibilityState !== "visible") stop(); };
    window.addEventListener("pagehide", stop); window.addEventListener("offline", stop);
    document.addEventListener("visibilitychange", visibility);
    const restoreAttempt = ++folderAttempt.current;
    const retained = selectedFolder.current;
    const restoreFolderId = retained?.index === index && sameOwner(retained.owner, currentOwner())
      ? retained.folderId : initialFolderId;
    setFolderId(restoreFolderId ?? null);
    if (restoreFolderId) void index.getFolder(restoreFolderId).then(async (folder) => {
      if (!folder || !sameOwner(folder.owner, currentOwner())) return;
      const permission = await folder.handle.queryPermission({ mode: "readwrite" });
      if (current && restoreAttempt === folderAttempt.current && sameOwner(folder.owner, currentOwner())) {
        selectedFolder.current = { index, owner: { ...folder.owner }, folderId: folder.folderId };
        setFolderId(folder.folderId); setFolderReady(permission === "granted");
      }
    }).catch(() => { if (current) setMessage("이전에 선택한 저장 폴더를 확인할 수 없습니다."); });
    return () => {
      current = false; abort.abort(); unsubscribe(); unwatchCamera(); unbind(); stop();
      window.removeEventListener("pagehide", stop); window.removeEventListener("offline", stop);
      document.removeEventListener("visibilitychange", visibility);
      if (runtime.current === active) runtime.current = null;
    };
  }, [controller, index, initialFolderId,
    policy.version, policy.analysisScheduleVersion, policy.cadenceMs, policy.maxLatenessMs,
    policy.frameTimeoutMs, policy.processingTimeoutMs, policy.mimeType, policy.targetScope,
    storagePolicy.version, storagePolicy.retentionDays, storagePolicy.maxLocalImageBytes,
    storagePolicy.minFreeBytes, storagePolicy.maxTransferGraceMs,
    cameraConfig.width, cameraConfig.height, cameraConfig.jpegQuality]);

  useEffect(() => {
    let activeOwner: CaptureOwner | null = null;
    let maintenance: PhotoMaintenance | null = null;
    const confirmOwner = () => {
      const next = photoOwner(controller);
      if (next === activeOwner || sameOwner(activeOwner, next)) return;
      maintenance?.stop();
      maintenance = null;
      activeOwner = next;
      if (!next) return;
      // This legacy host has no live offline folder grant. Defer its sweep until online.
      const currentOwner = () => (typeof navigator === "undefined" || navigator.onLine !== false)
        && sameOwner(next, photoOwner(controller)) ? next : null;
      const store = createLocalPhotoStore({ index, locks: createBrowserCaptureLocks(), clock: { now: Date.now },
        currentOwner, authorizeRequest: async () => false, freeBytes: async () => null });
      maintenance = createPhotoMaintenance(store, () => setMessage("보관 기간이 지난 사진 일부를 정리하지 못했습니다. 저장 폴더 권한을 확인해 주세요."));
      if (document.visibilityState !== "hidden") void maintenance.run();
    };
    const unsubscribe = controller.subscribe(confirmOwner);
    const stopListening = onPhotoPageReturn(() => { void maintenance?.run(); });
    confirmOwner();
    return () => { unsubscribe(); stopListening(); maintenance?.stop(); };
  }, [controller, index]);

  const chooseFolder = async () => {
    const selectedOwner = owner(), life = lifetime.current;
    if (!selectedOwner || !life || life.signal.aborted) return;
    const attempt = ++folderAttempt.current;
    const valid = () => !life.signal.aborted && attempt === folderAttempt.current && sameOwner(selectedOwner, owner());
    try {
      const picker = (window as unknown as { showDirectoryPicker?: (options: { mode: "readwrite" }) => Promise<PhotoDirectoryHandle> }).showDirectoryPicker;
      if (!picker) { setMessage("이 브라우저에서는 기기 폴더 저장을 지원하지 않습니다."); return; }
      const handle = await picker.call(window, { mode: "readwrite" });
      if (!valid()) return;
      const selectedId = crypto.randomUUID();
      await index.rememberFolder({ folderId: selectedId, owner: selectedOwner, handle });
      if (!valid()) return;
      const permission = await handle.queryPermission({ mode: "readwrite" });
      if (!valid()) return;
      selectedFolder.current = { index, owner: { ...selectedOwner }, folderId: selectedId };
      setFolderId(selectedId); setFolderReady(permission === "granted"); onFolderSelected(selectedId); setMessage(null);
    } catch { if (valid()) setMessage("저장 폴더가 선택되지 않았거나 접근할 수 없습니다."); }
  };
  const prepareCamera = async () => {
    const active = runtime.current, life = lifetime.current, selectedOwner = owner();
    if (!active || !life || !selectedOwner || life.signal.aborted) return;
    const attempt = ++cameraAttempt.current;
    const valid = () => !life.signal.aborted && attempt === cameraAttempt.current
      && runtime.current === active && sameOwner(selectedOwner, owner());
    setPreparing(true); setMessage(null);
    try {
      await active.camera.start(life.signal);
      if (!valid()) return;
      setCameraReady(active.camera.getState().status === "ready");
    } catch (error) {
      if (valid()) {
        const code = error && typeof error === "object" && "code" in error ? String(error.code) : "";
        setMessage(cameraIssues[code] ?? "카메라를 준비하지 못했습니다. 다시 시도해 주세요.");
      }
    } finally { if (valid()) setPreparing(false); }
  };
  const begin = async () => {
    const active = runtime.current, binding = controller.captureBinding();
    if (!active || !binding || !folderId || !folderReady || !cameraReady) return;
    active.binding = binding;
    const started = await active.producer.start({ binding, captureStreamId: crypto.randomUUID(), slotIdPrefix: crypto.randomUUID(),
      policy, folderId, storagePolicy });
    if (!started && runtime.current === active) setMessage("촬영을 시작하지 못했습니다. 학습 상태나 다른 탭의 촬영 여부를 확인해 주세요.");
  };
  const stop = () => { cameraAttempt.current++; runtime.current?.producer.stop(); runtime.current?.camera.stop(); setCameraReady(false); setPreparing(false); };
  const capturing = state.phase === "running" || state.phase === "acquiring";
  return <section className={styles.panel} aria-label="학습 사진 촬영">
    <div><h2>학습 사진 촬영</h2><p>사진은 이 기기의 선택한 폴더에 저장하고, {storagePolicy.retentionDays}일 후 자동 정리합니다.</p></div>
    <video ref={video} className={styles.preview} muted playsInline aria-label="카메라 미리보기" />
    <dl><div><dt>저장 폴더</dt><dd>{folderReady ? "준비됨" : folderId ? "권한 확인 필요" : "선택 필요"}</dd></div>
      <div><dt>카메라</dt><dd>{preparing ? "준비 중" : cameraReady ? "준비됨" : "꺼짐"}</dd></div>
      <div><dt>촬영</dt><dd>{capturing ? "촬영 중" : "중지됨"}</dd></div></dl>
    <div className={styles.actions}>
      <button type="button" onClick={() => void chooseFolder()} disabled={!session.query || capturing}>저장 폴더 선택</button>
      <button type="button" onClick={() => void prepareCamera()} disabled={!session.query || preparing || cameraReady || capturing}>카메라 준비</button>
      <button type="button" onClick={() => void begin()} disabled={!session.captureAllowedBySession || !folderReady || !cameraReady || capturing || state.inFlight}>촬영 시작</button>
      <button type="button" onClick={stop} disabled={!capturing && !cameraReady && !preparing}>카메라 끄기</button>
    </div>
    <p className={styles.note}>학습을 시작한 뒤 촬영할 수 있습니다. 앱을 닫은 동안의 만료 사진 정리는 다음 실행 때 이어집니다.</p>
    {message && <p role="status" className={styles.message}>{message}</p>}
    {state.issue && <p role="status" className={styles.message}>{describeProducerIssue(state.issue)}</p>}
  </section>;
}
