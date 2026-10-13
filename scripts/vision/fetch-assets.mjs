import { createWriteStream, createReadStream, realpathSync } from 'node:fs';
import { mkdir, stat, rename, writeFile, copyFile, readdir } from 'node:fs/promises';
import { dirname, resolve, join } from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { createHash } from 'node:crypto';
import { createRequire } from 'node:module';

// Explicit preparation command, never called by a page visit. Weights stay Git ignored.
const root = resolve('.local/vision-assets');
const targets = [
  {
    id: 'small-vlm', repo: 'HuggingFaceTB/SmolVLM-500M-Instruct',
    revision: 'a7da5b986cb59b408707209984f360a5f4ad7e47',
    models: ['decoder_model_merged_q4f16.onnx', 'embed_tokens_q4f16.onnx', 'vision_encoder_q4f16.onnx'],
  },
  {
    id: 'gemma', repo: 'onnx-community/gemma-4-E2B-it-ONNX',
    revision: '7c6d3d1d4092253ea241428e88312ab34bfa9c26',
    models: ['decoder_model_merged_q4f16.onnx', 'decoder_model_merged_q4f16.onnx_data',
      'embed_tokens_q4f16.onnx', 'embed_tokens_q4f16.onnx_data',
      'vision_encoder_q4f16.onnx', 'vision_encoder_q4f16.onnx_data',
      'audio_encoder_q4f16.onnx', 'audio_encoder_q4f16.onnx_data'],
  },
];
const chosen = process.argv.slice(2);
if (!chosen.length || chosen.some(x => !['lightweight', 'small-vlm', 'gemma'].includes(x))) {
  throw new Error('Usage: node scripts/vision/fetch-assets.mjs lightweight small-vlm gemma (choose explicitly)');
}
const manifest = [];
async function digest(path) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(path)) hash.update(chunk);
  return hash.digest('hex');
}
async function download(url, path, expectedBytes) {
  await mkdir(dirname(path), { recursive: true });
  let size;
  try { size = (await stat(path)).size; } catch { /* not downloaded */ }
  if (size !== expectedBytes || !size) {
    const response = await fetch(url);
    if (!response.ok || !response.body) throw new Error(`${response.status}: ${url}`);
    await pipeline(Readable.fromWeb(response.body), createWriteStream(`${path}.part`));
    size = (await stat(`${path}.part`)).size;
    if (expectedBytes && size !== expectedBytes) throw new Error(`Size mismatch ${url}: ${size}/${expectedBytes}`);
    await rename(`${path}.part`, path);
    console.log(`Fetched ${url.split('/').at(-1)} (${size} bytes)`);
  }
  manifest.push({ url, relativePath: path.slice(root.length + 1), bytes: size, sha256: await digest(path) });
}
for (const target of targets.filter(t => chosen.includes(t.id))) {
  const metadataResponse = await fetch(`https://huggingface.co/api/models/${target.repo}/revision/${target.revision}?blobs=true`);
  if (!metadataResponse.ok) throw new Error(`Model metadata ${metadataResponse.status}`);
  const metadata = await metadataResponse.json();
  const wanted = metadata.siblings.filter(f =>
    (!f.rfilename.includes('/') && /\.(json|txt|jinja)$/.test(f.rfilename)) ||
    target.models.some(m => f.rfilename === `onnx/${m}`));
  const queue = [...wanted];
  // Two streams avoid buffering several multi-GB files in RAM.
  await Promise.all(Array.from({ length: 2 }, async () => {
    while (queue.length) {
      const item = queue.shift();
      const url = `https://huggingface.co/${target.repo}/resolve/${target.revision}/${item.rfilename}`;
      await download(url, join(root, 'models', target.repo, 'resolve', target.revision, item.rfilename), item.size ?? item.lfs?.size);
    }
  }));
}
if (chosen.includes('lightweight')) {
  await download('https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite', join(root, 'mediapipe', 'efficientdet_lite0.tflite'), 4602795);
  await download('https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task', join(root, 'mediapipe', 'pose_landmarker_lite.task'), 5777746);
}
// Local runtime copies are also optional development assets.
for (const file of ['vision_wasm_internal.js', 'vision_wasm_internal.wasm', 'vision_wasm_nosimd_internal.js', 'vision_wasm_nosimd_internal.wasm']) {
  const to = join(root, 'runtime', 'mediapipe', file);
  await mkdir(dirname(to), { recursive: true });
  await copyFile(resolve('frontend/node_modules/@mediapipe/tasks-vision/wasm', file), to);
}
const requireFromTransformers = createRequire(realpathSync(resolve('frontend/node_modules/@huggingface/transformers/package.json')));
const ortDist = dirname(requireFromTransformers.resolve('onnxruntime-web'));
for (const file of (await readdir(ortDist)).filter(f => /^ort-wasm-.*\.(mjs|wasm)$/.test(f))) {
  const to = join(root, 'runtime', 'ort', file);
  await mkdir(dirname(to), { recursive: true });
  await copyFile(join(ortDist, file), to);
}
await writeFile(join(root, `manifest-${chosen.join('-')}.json`), JSON.stringify({ collectedAt: new Date().toISOString(), source: 'public pinned model files; local mirror; not browser wire/RAM', files: manifest }, null, 2));
console.log(`Prepared ${manifest.length} files. This is a local mirror; browser load and inference still require validation.`);
