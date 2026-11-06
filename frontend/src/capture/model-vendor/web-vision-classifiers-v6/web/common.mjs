export const AXES = Object.freeze(['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing']);
export const SPLITS = Object.freeze(['train', 'validation', 'evaluation', 'external-human', 'external-synthetic']);
export const PREPROCESS = Object.freeze({ size: 224, paddingValue: 114, resize: 'letterbox',
  interpolation: 'bilinear', mean: Object.freeze([0.485, 0.456, 0.406]), std: Object.freeze([0.229, 0.224, 0.225]),
  views: Object.freeze([Object.freeze({ kind: 'full' })]) });

export function experimentError(code, message, details = null) {
  return Object.assign(new Error(message), { code, details });
}
export function requireCondition(condition, message, code = 'input_error') {
  if (!condition) throw experimentError(code, message);
}
export async function sha256(bytes) {
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(digest), value => value.toString(16).padStart(2, '0')).join('');
}
export function letterboxGeometry(width, height, size = PREPROCESS.size) {
  requireCondition([width, height, size].every(value => Number.isSafeInteger(value) && value > 0), 'Invalid image dimensions');
  const scale = Math.min(size / width, size / height);
  const resizedWidth = Math.max(1, Math.floor(width * scale + 0.5));
  const resizedHeight = Math.max(1, Math.floor(height * scale + 0.5));
  return { width, height, size, resizedWidth, resizedHeight,
    padLeft: Math.floor((size - resizedWidth) / 2), padTop: Math.floor((size - resizedHeight) / 2),
    scaleX: resizedWidth / width, scaleY: resizedHeight / height };
}
export function rgbaToNormalizedChw(rgba, profile = PREPROCESS) {
  const pixels = profile.size ** 2;
  requireCondition((rgba instanceof Uint8Array || rgba instanceof Uint8ClampedArray) && rgba.length === pixels * 4,
    'Unexpected RGBA byte count');
  const values = new Float32Array(pixels * 3);
  for (let channel = 0; channel < 3; channel++) {
    for (let index = 0; index < pixels; index++) {
      values[channel * pixels + index] = (rgba[index * 4 + channel] / 255 - profile.mean[channel]) / profile.std[channel];
    }
  }
  return values;
}
// Explicit half-pixel bilinear resize rather than browser-dependent canvas scaling.
// Input is the browser-decoded RGB raster; Python uses the same resize formula.
export function bilinearLetterboxRgba(rgba, width, height, profile = PREPROCESS) {
  requireCondition(rgba.length === width * height * 4, 'Unexpected source RGBA byte count');
  const geometry = letterboxGeometry(width, height, profile.size);
  const output = new Uint8ClampedArray(profile.size * profile.size * 4);
  for (let i = 0; i < output.length; i += 4) {
    output[i] = output[i + 1] = output[i + 2] = profile.paddingValue; output[i + 3] = 255;
  }
  const { resizedWidth: dw, resizedHeight: dh, padLeft, padTop } = geometry;
  for (let dy = 0; dy < dh; dy++) {
    const sy = Math.max(0, Math.min(height - 1, (dy + 0.5) * height / dh - 0.5));
    const y0 = Math.floor(sy), y1 = Math.min(height - 1, y0 + 1), fy = sy - y0;
    for (let dx = 0; dx < dw; dx++) {
      const sx = Math.max(0, Math.min(width - 1, (dx + 0.5) * width / dw - 0.5));
      const x0 = Math.floor(sx), x1 = Math.min(width - 1, x0 + 1), fx = sx - x0;
      const target = ((dy + padTop) * profile.size + dx + padLeft) * 4;
      for (let channel = 0; channel < 3; channel++) {
        const top = rgba[(y0 * width + x0) * 4 + channel] * (1 - fx) + rgba[(y0 * width + x1) * 4 + channel] * fx;
        const bottom = rgba[(y1 * width + x0) * 4 + channel] * (1 - fx) + rgba[(y1 * width + x1) * 4 + channel] * fx;
        output[target + channel] = Math.floor(top * (1 - fy) + bottom * fy + 0.5);
      }
    }
  }
  return { rgba: output, geometry };
}
export function validateViews(views) {
  requireCondition(Array.isArray(views) && [1, 2].includes(views.length), 'One full view or full plus lower-desk view required');
  requireCondition(views[0]?.kind === 'full' && Object.keys(views[0]).length === 1, 'View zero must be the full image');
  if (views.length === 2) {
    const crop = views[1];
    requireCondition(crop?.kind === 'crop' && crop.left === 0 && crop.top === .35 && crop.right === 1 && crop.bottom === 1
      && crop.rounding === 'floor' && Object.keys(crop).length === 6, 'Desk crop must be the frozen lower 65 percent with floor rounding');
  }
  return views;
}
export function preprocessRasterRgba(rgba, width, height, profile = PREPROCESS) {
  requireCondition((rgba instanceof Uint8Array || rgba instanceof Uint8ClampedArray) && rgba.length === width * height * 4,
    'Unexpected original RGBA raster');
  requireCondition([width, height].every(value => Number.isSafeInteger(value) && value > 0), 'Invalid original raster size');
  const views = validateViews(profile.views ?? PREPROCESS.views), pixelsPerView = 3 * profile.size ** 2;
  const data = new Float32Array(views.length * pixelsPerView), geometries = [];
  for (let index = 0; index < views.length; index++) {
    const view = views[index], top = view.kind === 'full' ? 0 : Math.floor(height * view.top);
    const crop = { left: 0, top, width, height: height - top };
    const raster = top === 0 ? rgba : rgba.slice(top * width * 4);
    const resized = bilinearLetterboxRgba(raster, crop.width, crop.height, profile);
    data.set(rgbaToNormalizedChw(resized.rgba, profile), index * pixelsPerView);
    geometries.push({ index, kind: view.kind, crop, letterbox: resized.geometry });
  }
  return { data, geometry: { width, height, viewCount: views.length, views: geometries } };
}
export async function preprocessImage(blob, profile = PREPROCESS) {
  requireCondition(blob instanceof Blob && blob.size > 0, 'Missing image Blob');
  requireCondition(typeof createImageBitmap === 'function' && typeof OffscreenCanvas === 'function', 'Worker raster decoding unavailable', 'unsupported');
  let bitmap;
  try {
    bitmap = await createImageBitmap(blob, { imageOrientation: 'from-image', premultiplyAlpha: 'none', colorSpaceConversion: 'default' });
    const canvas = new OffscreenCanvas(bitmap.width, bitmap.height);
    const context = canvas.getContext('2d', { willReadFrequently: true });
    requireCondition(context, '2D canvas unavailable', 'unsupported');
    context.drawImage(bitmap, 0, 0);
    const prepared = preprocessRasterRgba(context.getImageData(0, 0, bitmap.width, bitmap.height).data, bitmap.width, bitmap.height, profile);
    const bytesPerView = 3 * profile.size ** 2 * Float32Array.BYTES_PER_ELEMENT;
    const inputViews = [];
    for (const view of prepared.geometry.views) inputViews.push({ ...view,
      tensorSha256: await sha256(prepared.data.buffer.slice(view.index * bytesPerView, (view.index + 1) * bytesPerView)) });
    return { ...prepared, inputViews, inputSha256: await sha256(prepared.data.buffer) };
  } finally { bitmap?.close(); }
}
export function sigmoid(value) {
  requireCondition(Number.isFinite(value), 'Nonfinite output logit', 'invalid_output');
  return value >= 0 ? 1 / (1 + Math.exp(-value)) : Math.exp(value) / (1 + Math.exp(value));
}
export function validateModel(model) {
  requireCondition(typeof model?.modelId === 'string' && /^[A-Za-z0-9_-]+$/.test(model.modelId), 'Invalid model ID');
  requireCondition(model.inputKind === 'image', 'v6 supports the frozen image-view input contract');
  requireCondition(JSON.stringify(model.axes) === JSON.stringify(AXES), 'Model axes must match fixed order');
  requireCondition(model.onnx?.url && Number.isSafeInteger(model.onnx.bytes) && model.onnx.bytes > 0
    && /^[a-f0-9]{64}$/.test(model.onnx.sha256), 'Model bytes/SHA manifest required');
  requireCondition(typeof model.inputName === 'string' && typeof model.outputName === 'string', 'Input/output names required');
  const profile = model.preprocess ?? PREPROCESS;
  const views = validateViews(profile.views ?? PREPROCESS.views);
  const expected = [views.length, 3, 224, 224];
  requireCondition(JSON.stringify(model.inputShape) === JSON.stringify(expected), 'Unexpected model input shape');
  requireCondition(model.inputName === 'images' && model.outputName === 'logits', 'v6 graph names must be images and logits');
  if (model.inputKind === 'image') {
    requireCondition(['size', 'paddingValue', 'resize', 'interpolation'].every(key => profile[key] === PREPROCESS[key]),
      'Preprocess must match frozen 224 RGB letterbox geometry');
    requireCondition(['mean', 'std'].every(key => Array.isArray(profile[key]) && profile[key].length === 3
      && profile[key].every(value => Number.isFinite(value) && value >= 0 && value <= 1))
      && profile.std.every(value => value > 0), 'Three finite channel mean/std values required');
  }
  const calibration = model.calibration;
  const validationSelected = calibration?.split === 'validation';
  const zeroShotPreset = calibration?.split === null && calibration?.fitting === false
    && calibration?.method === 'pre-fixed-zero-shot-threshold';
  requireCondition(validationSelected || zeroShotPreset,
    'Threshold provenance must be validation-only or explicitly pre-fixed zero-shot (split=null,fitting=false)');
  for (const axis of AXES) {
    const threshold = model.thresholds?.[axis];
    requireCondition(Number.isFinite(threshold) && threshold >= 0 && threshold <= 1, `Missing threshold: ${axis}`);
    const band = model.abstention?.[axis];
    if (band) requireCondition(model.abstentionProtocol?.frozenBeforeEvaluation === true
      && model.abstentionProtocol?.selectionSplit === 'validation'
      && typeof model.abstentionProtocol?.sha256 === 'string' && /^[a-f0-9]{64}$/.test(model.abstentionProtocol.sha256)
      && Number.isFinite(band.low) && Number.isFinite(band.high)
      && band.low >= 0 && band.high <= 1 && band.low <= threshold && band.high >= threshold, `Invalid abstention: ${axis}`);
  }
  return model;
}
export function classifyLogits(values, model) {
  requireCondition(values.length === AXES.length, 'Expected four independent logits', 'invalid_output');
  const probabilities = {}, observations = {};
  AXES.forEach((axis, index) => {
    const probability = sigmoid(values[index]); probabilities[axis] = probability;
    const band = model.abstention?.[axis];
    observations[axis] = band && probability >= band.low && probability <= band.high ? 'unknown'
      : probability >= model.thresholds[axis] ? 'yes' : 'no';
  });
  return { probabilities, observations };
}
export function summarize(records, { phase = 'evaluation' } = {}) {
  requireCondition(['evaluation', 'diagnostic'].includes(phase), 'Evaluation or diagnostic summary phase required');
  const rows = records.filter(row => row.phase === phase);
  const samples = new Set(rows.map(row => row.sampleId));
  const axes = Object.fromEntries(AXES.map(axis => [axis, { evaluatedRuns: 0, matches: 0, errors: 0, abstained: 0,
    groundTruthUnknown: 0, uniquePhotos: 0, bySample: {} }]));
  for (const row of rows) {
    for (const axis of AXES) {
      const value = axes[axis];
      if (row.labels?.[axis] === 'unknown' || !row.labels?.[axis]) { value.groundTruthUnknown++; continue; }
      value.evaluatedRuns++;
      const observation = row.observations?.[axis];
      if (row.runStatus !== 'ok') value.errors++;
      else if (observation === 'unknown') value.abstained++;
      else if (observation === row.labels[axis]) value.matches++;
      else value.errors++;
      (value.bySample[row.sampleId] ??= []).push({ repetition: row.repetition, runStatus: row.runStatus,
        expected: row.labels[axis], observed: observation ?? null });
    }
  }
  for (const value of Object.values(axes)) value.uniquePhotos = Object.keys(value.bySample).length;
  return { phase, qualityExcluded: phase === 'diagnostic', evaluationRuns: rows.length, uniquePhotos: samples.size, axes,
    warning: 'Repeated inference is not additional unique-image evidence. Synthetic and human splits must be reviewed separately.' };
}
const csvCell = value => `"${String(value ?? '').replaceAll('"', '""')}"`;
export function recordsToCsv(records) {
  const columns = ['runId', 'modelId', 'provider', 'sampleId', 'split', 'groupId', 'labelSource', 'phase', 'repetition',
    'runStatus', 'sampleSha256', 'modelSha256', 'inputSha256', 'viewCount', 'preprocessMs', 'inferenceMs', 'pipelineMs', 'endToEndMs', 'error'];
  for (const axis of AXES) columns.push(`${axis}_expected`, `${axis}_observed`, `${axis}_probability`, `${axis}_logit`);
  return [columns.map(csvCell).join(','), ...records.map(record => {
    const row = { ...record, ...record.timings, viewCount: record.geometry?.viewCount, error: record.error ? JSON.stringify(record.error) : '' };
    AXES.forEach((axis, index) => Object.assign(row, { [`${axis}_expected`]: record.labels?.[axis],
      [`${axis}_observed`]: record.observations?.[axis], [`${axis}_probability`]: record.probabilities?.[axis], [`${axis}_logit`]: record.logits?.[index] }));
    return columns.map(column => csvCell(row[column])).join(',');
  })].join('\n') + '\n';
}
