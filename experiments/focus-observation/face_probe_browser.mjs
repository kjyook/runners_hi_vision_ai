import {FaceLandmarker, FilesetResolver} from '/runtime/vision_bundle.mjs';

const status = document.getElementById('status');
let detector;
try {
  const manifest = await (await fetch('/manifest.json')).json();
  const started = performance.now();
  const vision = await FilesetResolver.forVisionTasks('/runtime/wasm');
  detector = await FaceLandmarker.createFromOptions(vision, {
    canvas: document.createElement('canvas'),
    baseOptions: {modelAssetPath: '/model.task', delegate: 'CPU'},
    runningMode: 'IMAGE', numFaces: 4, minFaceDetectionConfidence: .5,
    minFacePresenceConfidence: .5, outputFaceBlendshapes: false,
    outputFacialTransformationMatrixes: true,
  });
  const initializationMs = performance.now()-started;
  const rows = [];
  for (const sample of manifest.samples) {
    const img = new Image();
    img.src = sample.url;
    await img.decode();
    const before = performance.now();
    try {
      const result = detector.detect(img);
      const milliseconds = performance.now()-before;
      rows.push({sampleId: sample.sampleId, sha256: sample.sha256,
        width: img.naturalWidth, height: img.naturalHeight, status: 'ok', milliseconds,
        faces: result.faceLandmarks.map((landmarks, index) => ({
          landmarks: landmarks.map(p => [p.x, p.y, p.z]),
          transform: result.facialTransformationMatrixes[index] ? {
            rows: result.facialTransformationMatrixes[index].rows,
            columns: result.facialTransformationMatrixes[index].columns,
            data: Array.from(result.facialTransformationMatrixes[index].data),
          } : null,
        })),
      });
    } catch (error) {
      rows.push({sampleId: sample.sampleId, sha256: sample.sha256, status: 'failed',
        error: String(error), stack: error.stack, milliseconds: performance.now()-before, faces: []});
    }
    status.textContent = `${rows.length}/${manifest.samples.length} 처리`;
    // Yield between images; no camera, frame stream, or parallel inference.
    await new Promise(resolve => setTimeout(resolve, 0));
  }
  detector.close(); detector = null;
  const response = await fetch('/result', {method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({token: manifest.token, source: manifest.source, rows,
      userAgent: navigator.userAgent, initializationMs, totalMs: performance.now()-started,
      delegate: 'CPU', inferenceOrder: 'serial', runtimeThreads: 'not exposed by task API'})});
  if (!response.ok) throw new Error(await response.text());
  status.textContent = '저장 완료';
} catch (error) {
  status.textContent = `실패: ${error}`;
  await fetch('/failure', {method: 'POST', body: String(error)}).catch(() => {});
} finally {
  detector?.close();
}
