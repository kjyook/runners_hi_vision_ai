"use client";

import { useEffect, useMemo, useRef, useState } from "react";
import { VISION_AXES, VISION_PROFILE, type VisionAdapterId, type VisionAxis, type VisionDeviceProfile, type VisionMetric, type VisionPhase, type VisionRunResult } from "@runners-high/contracts";
import { ControllerFailure, VisionController, VisionUiSelection, type ControllerSnapshot, type WorkerPort } from "../../lib/vision/controller";
import { clearVisionModelCache, inspectVisionStorage, probeVisionDevice } from "../../lib/vision/browser";
import { VISION_CANDIDATES } from "../../lib/vision/registry";
import { FIXTURE_IDS, type FixtureId } from "../../lib/vision/fixtures";
import { VISION_SAMPLE_HISTORY_KEY, VisionSampleInputLifecycle, applySampleHistory, canChangeSampleSplit, canEditSampleGroundTruth, createVisionSample, fetchVisionSamples, getSampleHistory, markSampleAnalysisStart, markSampleHistory, parseVisionSampleHistory, releaseVisionSamples, serializeVisionSampleHistory, type VisionSample, type VisionSampleHistory } from "../../lib/vision/samples";
import { exportVisionExperiment, visionRunsCsv, type VisionBatch, type VisionPrepareAttempt } from "../../lib/vision/export";
import { EvaluationInputError, renderVisionEvaluationMarkdown, summarizeVisionExperiment } from "../../lib/vision/evaluation";
import VisionComparison from "./vision-comparison";
import styles from "./vision-lab.module.css";

const AXIS_LABELS: Record<VisionAxis, string> = { person_visible: "사람 보임", head_down: "머리 숙임", phone_interaction: "휴대전화 상호작용", reading_or_writing: "읽기·필기" };
const OBS_LABELS = { yes: "관찰됨", no: "반대 근거", unknown: "보류" };
const STATE_LABELS = { idle: "준비 전", preparing: "모델 준비 중", ready: "실행 가능", running: "사진 분석 중", error: "재준비 필요", disposed: "해제됨" };
const byteText = (value: number): string => value >= 1e9 ? `${(value / 1e9).toFixed(2)} GB` : `${(value / 1e6).toFixed(2)} MB`;
function metricText(metric: VisionMetric, unit: "ms" | "bytes"): string { return metric.value === null ? `미측정 (${metric.reason})` : `${unit === "bytes" ? byteText(metric.value) : `${metric.value.toFixed(1)} ms`} · ${metric.status === "estimated" ? "추정" : "관측"}`; }
function download(text: string, filename: string, type: string) { const url = URL.createObjectURL(new Blob([text], { type })); const link = document.createElement("a"); link.href = url; link.download = filename; link.click(); setTimeout(() => URL.revokeObjectURL(url), 1_000); }

export default function VisionLab() {
  const controllerRef = useRef<VisionController | null>(null);
  const [snapshot, setSnapshot] = useState<ControllerSnapshot>({ state: "idle", adapterId: null, visible: true, progress: null, failure: null, preparation: null, prepareMs: null });
  const [device, setDevice] = useState<VisionDeviceProfile | null>(null);
  const [selection] = useState(() => new VisionUiSelection());
  const [selectionSnapshot, setSelectionSnapshot] = useState(() => selection.getSnapshot());
  const selected = selectionSnapshot.candidateId;
  const [assetBaseUrl, setAssetBaseUrl] = useState("http://127.0.0.1:8765/");
  const [useCache, setUseCache] = useState(true);
  const [fixture, setFixture] = useState<"actual" | FixtureId>("actual");
  const [samples, setSamples] = useState<VisionSample[]>([]);
  const samplesRef = useRef<VisionSample[]>([]);
  const [sampleHistory, setSampleHistory] = useState<VisionSampleHistory>({});
  const historyRef = useRef<VisionSampleHistory>({});
  const historyTrustedRef = useRef(false);
  const historyEditableRef = useRef(false);
  const [inputLifecycle] = useState(() => new VisionSampleInputLifecycle());
  const [historyPersistence, setHistoryPersistence] = useState<"loading" | "available" | "unavailable">("loading");
  const [runs, setRuns] = useState<VisionRunResult[]>([]);
  const [batches, setBatches] = useState<VisionBatch[]>([]);
  const [preparations, setPreparations] = useState<VisionPrepareAttempt[]>([]);
  const [rounds, setRounds] = useState(1);
  const [phase, setPhase] = useState<VisionPhase>("evaluation");
  const [busyInput, setBusyInput] = useState(false);
  const [batchRunning, setBatchRunning] = useState(false);
  const batchEpoch = useRef(0);
  const [notice, setNotice] = useState("모델 준비를 누르기 전에는 모델 파일을 받지 않습니다.");
  const [storage, setStorage] = useState<{ usage: number | null; quota: number | null; reason: string | null } | null>(null);
  const [notes, setNotes] = useState("");

  useEffect(() => {
    try { const history = parseVisionSampleHistory(localStorage.getItem(VISION_SAMPLE_HISTORY_KEY)); historyRef.current = history; historyTrustedRef.current = true; historyEditableRef.current = true; setSampleHistory(history); setHistoryPersistence("available"); }
    catch { historyTrustedRef.current = false; historyEditableRef.current = false; setHistoryPersistence("unavailable"); setNotice("사진 이력 저장소를 읽지 못했습니다. 새 사진 입력은 가능하며 분석·정답·split 편집은 보호를 위해 잠급니다."); }
    const controller = new VisionController(() => new Worker(new URL("../../lib/vision/vision.worker.ts", import.meta.url), { type: "module" }) as unknown as WorkerPort);
    controllerRef.current = controller;
    const unsubscribe = controller.subscribe(setSnapshot);
    const unsubscribeSelection = selection.subscribe(setSelectionSnapshot);
    const visibility = () => controller.setVisible(document.visibilityState !== "hidden");
    document.addEventListener("visibilitychange", visibility); visibility();
    void probeVisionDevice().then(setDevice);
    return () => { ++batchEpoch.current; unsubscribe(); unsubscribeSelection(); document.removeEventListener("visibilitychange", visibility); void controller.dispose(); controllerRef.current = null; releaseVisionSamples(samplesRef.current); };
  }, [selection]);
  const candidate = VISION_CANDIDATES.find((item) => item.id === selected)!;
  const busy = busyInput || selectionSnapshot.transitioning || snapshot.state === "preparing" || snapshot.state === "running" || batchRunning;
  const selectedSamples = samples.filter((sample) => phase === "evaluation" ? sample.split === "evaluation" : sample.split === "preparation");
  const exported = useMemo(() => exportVisionExperiment(samples, runs, batches, preparations, { deviceProfile: device, preparationState: snapshot.state, currentPreparation: snapshot.preparation, storageEstimate: storage }), [samples, runs, batches, preparations, device, snapshot.state, snapshot.preparation, storage]);
  const exportText = useMemo(() => JSON.stringify(exported, null, 2), [exported]);
  const comparison = useMemo(() => {
    try { return { summary: summarizeVisionExperiment(exported), error: null }; }
    catch (error) { return { summary: null, error: error instanceof EvaluationInputError ? error.code : "evaluation_summary_unavailable" }; }
  }, [exported]);

  function persistSampleHistory(history: VisionSampleHistory): boolean {
    historyRef.current = history; setSampleHistory(history);
    // A failed read must never be replaced with an empty, falsely trusted store.
    if (!historyTrustedRef.current) return false;
    try { localStorage.setItem(VISION_SAMPLE_HISTORY_KEY, serializeVisionSampleHistory(history)); historyEditableRef.current = true; setHistoryPersistence("available"); return true; }
    catch { historyEditableRef.current = false; setHistoryPersistence("unavailable"); setNotice("사진 이력을 저장할 수 없어 분석·정답·split 편집을 잠급니다. 사진·라벨·원래 이름은 저장하지 않습니다."); return false; }
  }
  const labelLocked = (sample: VisionSample) => historyPersistence !== "available" || !canEditSampleGroundTruth(sample, sampleHistory);

  async function chooseModel(id: VisionAdapterId) {
    if (inputLifecycle.isReading()) return;
    if (id === selection.getSnapshot().candidateId && !busy) return;
    ++batchEpoch.current; inputLifecycle.invalidateBatch(); setBatchRunning(false);
    const current = await selection.transition(id, async () => { await controllerRef.current?.dispose(); });
    if (current) setNotice("전환 전 모델 Worker를 종료했습니다. 선택한 모델만 다시 준비하세요.");
  }
  async function prepare() {
    if (!device || !controllerRef.current || busy || inputLifecycle.isReading() || selection.getSnapshot().transitioning) return;
    const adapterId = selection.getPrepareAdapterId();
    const start = performance.now();
    const requestedBase = assetBaseUrl.trim();
    const attempt = { id: `prepare-${crypto.randomUUID()}`, adapterId, source: fixture === "actual" ? "actual" as const : "fixture" as const, startedAt: new Date().toISOString(), cacheRequested: useCache, assetSource: !requestedBase ? "official-remote" as const : /^https?:\/\/(127\.0\.0\.1|localhost)(:|\/)/.test(requestedBase) ? "local-mirror" as const : "custom" as const, deviceProfile: device, profileVersion: VISION_PROFILE.version, promptHash: VISION_PROFILE.promptHash };
    try {
      const preparation = await controllerRef.current.prepare(adapterId, { deviceProfile: device, assetBaseUrl: requestedBase || undefined, useBrowserCache: useCache, fixtureId: fixture === "actual" ? undefined : fixture });
      setPreparations((previous) => [...previous, { ...attempt, preparation, prepareMs: performance.now() - start, status: "ok", reasonCode: null }]);
      setNotice(fixture === "actual" ? "선택 모델 준비 완료. 실제 적재 성공은 이 기기와 브라우저에서만 확인됩니다." : "FIXTURE 준비 완료. 실제 이미지 분석과 모델 측정이 아닙니다.");
      setStorage(await inspectVisionStorage());
    } catch (error) { setPreparations((previous) => [...previous, { ...attempt, preparation: null, prepareMs: performance.now() - start, status: error instanceof ControllerFailure ? error.status : "load_error", reasonCode: error instanceof ControllerFailure ? error.reasonCode : "prepare_failed" }]); setNotice("모델 준비가 중단되거나 실패했습니다. 원인 코드를 확인하고 다시 준비하세요."); }
  }
  async function replaceSamples(next: VisionSample[]) {
    ++batchEpoch.current; inputLifecycle.replaceDataset(); setBatchRunning(false);
    if (controllerRef.current?.getSnapshot().state === "running") controllerRef.current.cancel();
    let history = historyRef.current;
    for (const sample of next) history = markSampleHistory(history, sample, sample.historySeed);
    persistSampleHistory(history);
    const imported = applySampleHistory(next, history);
    releaseVisionSamples(samplesRef.current); samplesRef.current = imported; setSamples(imported);
    // Clearing result rows never resets independent exposure/reservation history.
    setRuns([]); setBatches([]);
  }
  async function addFiles(files: FileList | null) {
    if (!files?.length || busy || busyInput) return;
    const inputToken = inputLifecycle.beginInput();
    if (inputToken === null) return;
    setBusyInput(true);
    const next: VisionSample[] = [];
    try { for (const file of Array.from(files)) next.push(await createVisionSample(file, `sample-${String(next.length + 1).padStart(3, "0")}`)); await replaceSamples(next); setNotice(`${next.length}개 로컬 사진을 브라우저에서 읽었습니다. 출력 보기 전 관찰 정답을 표시하세요.`); }
    catch { releaseVisionSamples(next); setNotice("사진 묶음을 읽지 못했습니다."); }
    finally { if (inputLifecycle.finishInput(inputToken)) setBusyInput(false); }
  }
  async function loadLocalSamples() {
    if (busy || busyInput) return;
    const inputToken = inputLifecycle.beginInput();
    if (inputToken === null) return;
    setBusyInput(true);
    try { const next = await fetchVisionSamples(assetBaseUrl.trim()); await replaceSamples(next); setNotice(`${next.length}개 로컬 재현 표본을 불러왔습니다. 학원 학생 사진 성능은 미측정입니다.`); }
    catch (error) { setNotice(`로컬 표본 불러오기 실패: ${error instanceof Error ? error.message : "sample_load_failed"}`); }
    finally { if (inputLifecycle.finishInput(inputToken)) setBusyInput(false); }
  }
  function editLabel(id: string, axis: VisionAxis, value: "yes" | "no" | "unknown") {
    const target = samplesRef.current.find((sample) => sample.id === id);
    if (busy || inputLifecycle.isReading() || !historyEditableRef.current || !target || !canEditSampleGroundTruth(target, historyRef.current)) { setNotice("이미 분석한 사진/group의 정답은 사후 편집할 수 없습니다. 새 사진으로 출력 전 정답을 표시하세요."); return; }
    const next = samples.map((sample) => sample.id === id ? { ...sample, groundTruth: { ...sample.groundTruth, [axis]: value }, labelSource: "human" as const, labelAvailability: { ...sample.labelAvailability, [axis]: true }, labelProvenance: { ...sample.labelProvenance, [axis]: "human_visual_label_before_output" } } : sample);
    samplesRef.current = next; setSamples(next);
  }
  function editSplit(id: string, split: "preparation" | "evaluation") {
    const target = samples.find((sample) => sample.id === id);
    const group = samplesRef.current.filter((sample) => sample.groupId === target?.groupId);
    if (busy || inputLifecycle.isReading() || !historyEditableRef.current || !target || !group.every((sample) => canChangeSampleSplit(sample, split, historyRef.current))) { setNotice("분석 이력이 있거나 준비·워밍업에 예약한 사진/group은 평가셋으로 이동할 수 없습니다."); return; }
    const next = samples.map((sample) => sample.groupId === target?.groupId ? { ...sample, split } : sample);
    samplesRef.current = next; setSamples(next);
  }
  async function runBatch() {
    const controller = controllerRef.current;
    if (!controller || snapshot.state !== "ready" || busy || inputLifecycle.isReading() || !historyEditableRef.current || !selectedSamples.length || !snapshot.visible) return;
    let binding: { adapterId: VisionAdapterId; source: "actual" | "fixture" };
    try { binding = selection.getReadyBinding(controller.getSnapshot()); }
    catch { setNotice("선택 전환 중이거나 선택한 모델과 준비 모델이 다릅니다. 선택 모델을 다시 준비하세요."); return; }
    const datasetHandle = inputLifecycle.beginBatch();
    if (datasetHandle === null) return;
    const epoch = ++batchEpoch.current;
    const id = `batch-${crypto.randomUUID()}`;
    const plannedSamples = [...selectedSamples];
    const repetitionN = phase === "warmup" ? 1 : rounds;
    const prepareAttempt = [...preparations].reverse().find((entry) => entry.status === "ok" && entry.adapterId === binding.adapterId && entry.source === binding.source && entry.preparation?.modelRevision === controller.getSnapshot().preparation?.modelRevision);
    const batch: VisionBatch = { id, adapterId: binding.adapterId, source: binding.source, phase, repetitionN, sampleIds: plannedSamples.map((sample) => sample.id), startedAt: new Date().toISOString(), runIds: [], state: "running", prepareAttemptId: prepareAttempt?.id };
    setBatches((previous) => [...previous, batch]); setBatchRunning(true);
    let completed = true;
    try {
      for (let repetitionIndex = 1; repetitionIndex <= repetitionN; repetitionIndex++) {
        for (const sample of plannedSamples) {
          if (epoch !== batchEpoch.current || !inputLifecycle.isCurrentBatch(datasetHandle)) { completed = false; break; }
          await controller.waitUntilVisible();
          if (epoch !== batchEpoch.current || !inputLifecycle.isCurrentBatch(datasetHandle)) { completed = false; break; }
          const ready = selection.getReadyBinding(controller.getSnapshot());
          if (ready.adapterId !== batch.adapterId || ready.source !== batch.source) throw new ControllerFailure("cancelled", "batch_model_binding_changed");
          if (phase === "evaluation" && getSampleHistory(sample, historyRef.current).preparationReserved) throw new ControllerFailure("cancelled", "preparation_sample_cannot_be_evaluated");
          // Persist before starting to protect a reload during in-flight output.
          if (!persistSampleHistory(markSampleAnalysisStart(historyRef.current, sample, phase))) throw new ControllerFailure("cancelled", "sample_history_not_persisted");
          const image = sample.inputError ? new Blob([], { type: "image/png" }) : sample.image;
          const result = await controller.analyze(image, { sampleId: sample.id, phase, repetitionIndex });
          // Anonymous IDs are reused by new inputs; an ID alone is not ownership.
          // Stopping a batch prevents new work, but its already-started attempt
          // still belongs in that batch's denominator. Only a new dataset may
          // discard a late result, even if anonymous IDs happen to match.
          if (!inputLifecycle.isCurrentDataset(datasetHandle) || !samplesRef.current.some((current) => current.id === sample.id && current.sha256 === sample.sha256)) { completed = false; break; }
          persistSampleHistory(markSampleHistory(historyRef.current, sample, { outputExposed: true }));
          setRuns((previous) => [...previous, result]);
          setBatches((previous) => previous.map((entry) => entry.id === id ? { ...entry, runIds: [...entry.runIds, result.runId] } : entry));
          if (controller.getSnapshot().state !== "ready") { completed = false; break; }
        }
        if (!completed) break;
      }
    } catch { completed = false; }
    finally {
      inputLifecycle.finishBatch(datasetHandle);
      setBatches((previous) => previous.map((entry) => entry.id === id ? { ...entry, state: completed ? "complete" : "interrupted" } : entry));
      if (epoch === batchEpoch.current) setBatchRunning(false);
      if (epoch === batchEpoch.current) setNotice(completed ? "사진 묶음 실행 완료. 반복 실행 수와 고유 사진 수를 분리해 표시합니다." : "사진 묶음 실행 중단. 미시작 사진을 성공 결과로 계산하지 않습니다.");
    }
  }
  function cancel() { if (inputLifecycle.isReading()) return; ++batchEpoch.current; inputLifecycle.invalidateBatch(); setBatchRunning(false); controllerRef.current?.cancel(); setNotice("Worker 종료로 중지했습니다. 새 실행에는 모델 재준비가 필요합니다."); }
  async function releaseModel() { if (inputLifecycle.isReading()) return; await selection.transition(selection.getSnapshot().candidateId, async () => { await controllerRef.current?.dispose(); }); }
  async function changeFixture(next: "actual" | FixtureId) { if (inputLifecycle.isReading()) return; setFixture(next); ++batchEpoch.current; inputLifecycle.invalidateBatch(); setBatchRunning(false); await releaseModel(); }
  async function clearCache() { if (busy || inputLifecycle.isReading() || selection.getSnapshot().transitioning) return; await selection.transition(selection.getSnapshot().candidateId, async () => { await controllerRef.current?.dispose(); const result = await clearVisionModelCache(); setStorage(await inspectVisionStorage()); setNotice(result.state === "deleted" ? `모델 런타임 캐시 ${result.deleted.length}개 삭제. 다시 준비하면 필요한 파일을 받습니다.` : "캐시 API 미지원으로 삭제 여부를 관측할 수 없습니다."); }); }
  const lastRun = runs.at(-1);

  return <div className={styles.lab}>
    <header className={styles.header}><a href="/" className={styles.brand}>r <span>러너스 하이</span></a><span className={styles.pill}>WEB VISION LAB · SPEC-001 v1</span></header>
    <main>
      <section className={styles.intro}><p className={styles.eyebrow}>학생 디바이스의 로컬 연산을 위한 실험</p><h1>같은 사진, 세 가지 관찰 방식.</h1><p>관찰 품질과 다운로드·실행 비용을 비교합니다. 사진 속 시각 근거를 기록하며 내적 집중 상태를 판정하지 않습니다.</p></section>
      <section aria-labelledby="model-heading"><div className={styles.sectionHeading}><h2 id="model-heading">1. 모델 선택</h2><span>한 번에 한 모델만 적재</span></div><div className={styles.candidates}>{VISION_CANDIDATES.map((item, index) => <button type="button" key={item.id} onClick={() => void chooseModel(item.id)} disabled={selectionSnapshot.transitioning} aria-pressed={selected === item.id} className={`${styles.candidate} ${selected === item.id ? styles.selected : ""}`}><span className={styles.modelIndex}>0{index + 1}</span><strong>{item.title}</strong><span>{item.subtitle}</span><b>약 {byteText(item.estimatedBytes)}</b><small>{item.description}</small><em>{!device ? "지원 확인 중" : item.needsWebGPU ? device.webgpu.status === "available" ? "WebGPU 확인 · 실제 적재 필요" : "WebGPU 미지원" : "WASM 경로 · 실제 적재 필요"}</em></button>)}</div></section>
      <p className={styles.small}>크기는 공개 파일 합산 참고값입니다. 실제 전송량·캐시 복사·추론 RAM은 다른 값이며 관측 불가는 미측정으로 표시합니다.</p>
      <div className={styles.workspace}>
        <section className={styles.panel} aria-labelledby="input-heading"><div className={styles.sectionHeading}><h2 id="input-heading">2. 사진과 실험 조건</h2><span>사진 업로드 없음</span></div>
          <label className={styles.fileInput}>로컬 사진 묶음<input type="file" accept="image/*" multiple onChange={(event) => void addFiles(event.target.files)} disabled={busy || busyInput} /></label>
          <div className={styles.row}><button onClick={() => void loadLocalSamples()} disabled={busy || busyInput}>로컬 재현 표본 가져오기</button><span>{samples.length}장 · {busyInput ? "사진 읽는 중" : "브라우저에서만 처리"}</span></div>
          <label className={styles.field}>모델·표본 자산 주소<input value={assetBaseUrl} onChange={(event) => { if (!inputLifecycle.isReading()) setAssetBaseUrl(event.target.value); }} disabled={busy} placeholder="빈 값: 공식 모델 주소" /></label>
          <div className={styles.formGrid}><label>실행 구간<select value={phase} onChange={(event) => { if (!inputLifecycle.isReading()) setPhase(event.target.value as VisionPhase); }} disabled={busy}><option value="evaluation">평가셋</option><option value="preparation">준비셋 / smoke</option><option value="warmup">워밍업 (준비셋)</option></select></label><label>반복 횟수<select value={phase === "warmup" ? 1 : rounds} onChange={(event) => { if (!inputLifecycle.isReading()) setRounds(Number(event.target.value)); }} disabled={busy || phase === "warmup"}><option value="1">1회</option><option value="2">2회</option><option value="3">3회</option></select></label></div>
          <details className={styles.fixture}><summary>계약 fixture 경계 테스트</summary><p>fixture는 실제 모델 결과와 분리해 기록합니다.</p><label>실행 경로<select value={fixture} onChange={(event) => void changeFixture(event.target.value as "actual" | FixtureId)} disabled={busy}><option value="actual">실제 모델</option>{FIXTURE_IDS.map((id) => <option key={id} value={id}>FIXTURE · {id}</option>)}</select></label></details>
          <label className={styles.checkbox}><input type="checkbox" checked={useCache} onChange={(event) => { if (!inputLifecycle.isReading()) setUseCache(event.target.checked); }} disabled={busy} />모델 브라우저 캐시 사용</label>
          <div className={styles.actions}><button className={styles.primary} onClick={() => void prepare()} disabled={busy || !device}>선택 모델 준비</button><button onClick={() => void runBatch()} disabled={busy || historyPersistence !== "available" || snapshot.state !== "ready" || !selectedSamples.length || !snapshot.visible}>{selectedSamples.length}장 실행</button><button onClick={cancel} disabled={!busy || busyInput}>중지</button><button onClick={() => void releaseModel()} disabled={busy}>모델 해제</button><button onClick={() => void clearCache()} disabled={busy}>모델 캐시 삭제</button></div>
          <div className={styles.status} role="status"><strong>{selectionSnapshot.transitioning ? "선택 모델 전환 중" : STATE_LABELS[snapshot.state]}{!snapshot.visible ? " · 탭 숨김: 신규 실행 정지" : ""}</strong><span>{snapshot.progress?.message ?? notice}</span>{snapshot.progress?.loadedBytes !== undefined && <span>{byteText(snapshot.progress.loadedBytes)}{snapshot.progress.totalBytes ? ` / ${byteText(snapshot.progress.totalBytes)}` : " · 총량 미관측"}</span>}{snapshot.failure && <code>{snapshot.failure.status} / {snapshot.failure.reasonCode}</code>}</div>
          <p className={styles.small}>중지는 Worker 종료와 재준비 경계입니다. GPU 메모리 즉시 0·브라우저 백그라운드 연산 지속을 보장하지 않습니다.</p>
        </section>
        <aside className={styles.panel} aria-labelledby="device-heading"><h2 id="device-heading">기기와 측정</h2><dl className={styles.metrics}><dt>선택 모델</dt><dd>{candidate.title}</dd><dt>WebGPU</dt><dd>{device?.webgpu.status ?? "확인 중"}</dd><dt>shader-f16</dt><dd>{device ? device.webgpu.features.includes("shader-f16") ? "지원" : "미확인 / 미지원" : "확인 중"}</dd><dt>브라우저 메모리 힌트</dt><dd>{device?.deviceMemoryGB.value === null || !device ? "미측정" : `${device.deviceMemoryGB.value} GB · 대략값`}</dd><dt>모델 준비</dt><dd>{snapshot.prepareMs === null ? "미측정" : `${snapshot.prepareMs.toFixed(1)} ms · 관측`}</dd><dt>전송량</dt><dd>{snapshot.preparation ? metricText(snapshot.preparation.assetMetrics.downloadBytes, "bytes") : "미준비"}</dd><dt>캐시</dt><dd>{snapshot.preparation?.assetMetrics.cacheState ?? "not_checked"}</dd><dt>GPU 메모리</dt><dd>{snapshot.preparation ? metricText(snapshot.preparation.memoryMetrics.gpuBytes, "bytes") : "미측정"}</dd><dt>저장소 사용 / quota</dt><dd>{storage ? `${storage.usage === null ? "미측정" : byteText(storage.usage)} / ${storage.quota === null ? "미측정" : byteText(storage.quota)} · 브라우저 추정` : "미조회"}</dd></dl><p className={styles.small}>지원 API와 메모리 힌트는 여유 RAM이나 적재 성공 판정이 아닙니다. 학생 태블릿·수업 전체의 배터리·발열은 미측정입니다.</p><details><summary>프로파일 · 기기 상세</summary><pre>{JSON.stringify({ profile: { ...VISION_PROFILE, prompt: undefined }, device }, null, 2)}</pre></details></aside>
      </div>
      {!!samples.length && <section className={styles.panel} aria-labelledby="samples-heading"><div className={styles.sectionHeading}><h2 id="samples-heading">표본 · 출력 전 정답 표시</h2><span>파일명은 표시·내보내기하지 않습니다</span></div><p className={styles.small}>사진 SHA/group의 분석·노출·준비 예약 이력은 결과 비우기와 별도로 이 브라우저에 보존합니다. 같은 사진은 다시 입력하거나 새로고침해도 정답이 고정됩니다. 저장 상태: {historyPersistence}. 사진·정답·파일명은 저장하지 않습니다.</p><div className={styles.samples}>{samples.map((sample) => <article className={styles.sample} key={sample.id}>{/* Browser object URLs never reach the server or result export. */}<img src={sample.previewUrl} alt={`${sample.id} 로컬 관찰 사진`} /><div><strong>{sample.id}</strong><span>{sample.width ?? "?"} × {sample.height ?? "?"} · {sample.labelSource === "unlabelled" ? "정답 미확정" : sample.labelSource === "human" ? "사람 표시" : "제공 행동 참고 · 네 축 검토 미완료"}</span>{sample.inputError && <code>input_error / {sample.inputError}</code>}{labelLocked(sample) && <code>{historyPersistence === "available" ? "분석/노출 이력 · 정답 고정" : "이력 저장 불가 · 정답 고정"}</code>}{getSampleHistory(sample, sampleHistory).preparationReserved && <code>준비셋 예약 · 평가 이동 금지</code>}<label>표본 구간<select value={sample.split} disabled={busy || labelLocked(sample)} onChange={(event) => editSplit(sample.id, event.target.value as "preparation" | "evaluation")}><option value="preparation">준비셋</option><option value="evaluation" disabled={getSampleHistory(sample, sampleHistory).preparationReserved}>평가셋</option></select></label>{VISION_AXES.map((axis) => <label key={axis}>{AXIS_LABELS[axis]}{!sample.labelAvailability[axis] ? " · 정답 없음" : " · 정답 있음"}<select value={sample.groundTruth[axis]} disabled={busy || labelLocked(sample)} onChange={(event) => editLabel(sample.id, axis, event.target.value as "yes" | "no" | "unknown")}><option value="unknown">보류 / 불명확</option><option value="yes">관찰됨</option><option value="no">반대 근거</option></select></label>)}</div></article>)}</div></section>}
      <section className={styles.panel} aria-labelledby="result-heading"><div className={styles.sectionHeading}><h2 id="result-heading">3. 관찰 결과</h2><span>{runs.length}회 사진 시도 · {preparations.length}회 모델 준비</span></div>{preparations.map((entry) => <p className={styles.batch} key={entry.id}>{entry.adapterId} · {entry.source} · 준비 {entry.status} · {entry.prepareMs.toFixed(1)} ms · {entry.assetSource} · {entry.reasonCode ?? entry.preparation?.assetMetrics.cacheState}</p>)}{batches.map((batch) => <p key={batch.id} className={styles.batch}>{batch.adapterId} · {batch.source} · {batch.phase} · {batch.sampleIds.length}장 × {batch.repetitionN}회 = {batch.sampleIds.length * batch.repetitionN}회 예정 / {batch.runIds.length}회 시도 / {batch.sampleIds.length * batch.repetitionN - batch.runIds.length}회 미시작 · {batch.state}</p>)}<div className={styles.tableWrap}><table><thead><tr><th>표본 / 회차</th><th>후보 / 구간</th><th>실행 상태</th>{VISION_AXES.map((axis) => <th key={axis}>{AXIS_LABELS[axis]}</th>)}<th>추론 지연</th></tr></thead><tbody>{runs.map((run) => <tr key={run.runId}><td>{run.sampleId} / {run.repetitionIndex}</td><td>{run.adapterId}<small>{run.source} · {run.phase}</small></td><td>{run.runStatus}{run.reasonCode && <small>{run.reasonCode}</small>}</td>{VISION_AXES.map((axis) => <td key={axis}>{run.observations ? OBS_LABELS[run.observations[axis]] : "결과 없음"}{!run.capabilities[axis] && <small>미지원</small>}</td>)}<td>{metricText(run.timings.inferenceMs, "ms")}</td></tr>)}</tbody></table></div>{!runs.length && <p className={styles.empty}>사진과 모델을 준비하고 실행하면 결과가 여기에 쌓입니다.</p>}{lastRun && <details><summary>최근 실행 근거 · 자산 · 구간별 측정</summary><pre>{JSON.stringify(lastRun, null, 2)}</pre></details>}
        <div className={styles.actions}><button onClick={() => download(exportText, "vision-experiment.json", "application/json")} disabled={busy}>익명 JSON 내보내기</button><button onClick={() => download(visionRunsCsv(exported), "vision-runs.csv", "text/csv;charset=utf-8")} disabled={busy}>익명 CSV 내보내기</button><button disabled={busy} onClick={() => { if (!busy && !inputLifecycle.isReading()) { setRuns([]); setBatches([]); } }}>실행 결과 비우기</button></div><details><summary>익명 내보내기 내용 보기</summary><textarea className={styles.export} data-testid="vision-export-json" readOnly aria-label="익명 실험 JSON" value={exportText} /><pre data-testid="vision-export-readable">{exportText}</pre></details><details><summary>익명 CSV 내용 보기</summary><textarea className={styles.export} readOnly aria-label="익명 실험 CSV" value={visionRunsCsv(exported)} /><pre data-testid="vision-export-csv">{visionRunsCsv(exported)}</pre></details><p className={styles.small}>원시 모델 문장과 사진은 내보내지 않습니다. 지연은 실제 성공 실행과 실패 수를 함께 해석하고, 워밍업은 평가에 포함하지 않습니다.</p>
      </section>
      {comparison.summary ? <><VisionComparison summary={comparison.summary} /><div className={styles.actions}><button disabled={busy} onClick={() => download(JSON.stringify(comparison.summary, null, 2), "vision-summary.json", "application/json")}>비교 요약 JSON 내보내기</button><button disabled={busy} onClick={() => download(renderVisionEvaluationMarkdown(comparison.summary!), "vision-summary.md", "text/markdown;charset=utf-8")}>비교 요약 Markdown 내보내기</button></div></> : <p role="alert">비교 집계 보류 · {comparison.error}. 원본 익명 결과를 확인하세요.</p>}
      <section className={styles.learning}><div><p className={styles.eyebrow}>자원 경쟁 관찰용 학습 화면</p><h2>실행 중에도 메모 입력을 확인하세요.</h2><p>반응성·연속 실행·탭 전환을 재현하는 간단한 입력 화면입니다.</p></div><label>로컬 학습 메모<textarea value={notes} onChange={(event) => setNotes(event.target.value)} placeholder="입력 반응을 확인하세요. 메모는 저장하거나 내보내지 않습니다." /></label></section>
    </main><footer className={styles.footer}>러너스 하이 · 발표용 로컬 비교 실험 · 최종 제품 스택과 모델 채택은 미정</footer>
  </div>;
}
