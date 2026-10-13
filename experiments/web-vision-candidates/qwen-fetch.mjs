// SPEC-002 v1 / WI-02: explicit public pinned Qwen download, never a page side effect.
import { createReadStream, createWriteStream } from "node:fs";
import { mkdir, stat, rename, writeFile } from "node:fs/promises";
import { createHash } from "node:crypto";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import { resolve, join, dirname } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

export const MODEL_ID = "onnx-community/Qwen3.5-0.8B-ONNX-OPT";
export const MODEL_REVISION = "969350d5f4647ec9ac277110f8974c65d8c10e4b";
export const FILES = Object.freeze([
  {
    "path": "onnx/embed_tokens_q4.onnx",
    "bytes": 857,
    "sha256": "8773dcf4858f855bfce13def4356ca17e0bc516a477154496b6ffb6dd6d084dc",
    "gitBlobId": "18426336ba8cd40afbbf2c1c7335d748571f6f38"
  },
  {
    "path": "onnx/embed_tokens_q4.onnx_data",
    "bytes": 162897920,
    "sha256": "9210b1d26eb14136d3522584d17da14cc5f4b82b6f5607e6d80d59424a8cbe99",
    "gitBlobId": "55d714e3cc947d56fbb2a23ecf468511de206d57"
  },
  {
    "path": "onnx/vision_encoder_fp16.onnx",
    "bytes": 187476,
    "sha256": "7343242b844eed7288a7f6ef3f0dc57a7ceb5118c3f50547bb0458de5dfea645",
    "gitBlobId": "2a6179c47e29051240e26f064ba5a562f104b33f"
  },
  {
    "path": "onnx/vision_encoder_fp16.onnx_data",
    "bytes": 204798464,
    "sha256": "83a2b4babd9a146dd28cb925609413422f0ba0f47474c3e4704620f1190fbd25",
    "gitBlobId": "1dbc45f19930b37fa56f721f307481d255c1cd09"
  },
  {
    "path": "onnx/decoder_model_merged_q4.onnx",
    "bytes": 576621,
    "sha256": "7390858c80a67275d8cb81fb70f66a24d3b86fe333057c1312de09c184a2d41b",
    "gitBlobId": "00dd000f9aabb92cb06c5f495c02d3b56c789dcd"
  },
  {
    "path": "onnx/decoder_model_merged_q4.onnx_data",
    "bytes": 483655680,
    "sha256": "1a9165072dd51a9b6a917b6357a3686372b7429313022802cd4c9a730e8c9749",
    "gitBlobId": "aab3b410526225da1d48cd2a25b7b164b79bb981"
  },
  {
    "path": "config.json",
    "bytes": 2849,
    "sha256": null,
    "gitBlobId": "4ba3068385922dd464bb68f8e3a46f9f2a2ad598"
  },
  {
    "path": "generation_config.json",
    "bytes": 248,
    "sha256": null,
    "gitBlobId": "59ee4c198e909ccdc280d57660829658989582b2"
  },
  {
    "path": "preprocessor_config.json",
    "bytes": 336,
    "sha256": null,
    "gitBlobId": "4ae180b49f91e11d4da327d44edd9d4a909fe908"
  },
  {
    "path": "processor_config.json",
    "bytes": 1300,
    "sha256": null,
    "gitBlobId": "7ad6acdf4203f22b7b990e36ccc3a1fe38563d5e"
  },
  {
    "path": "tokenizer.json",
    "bytes": 19226111,
    "sha256": "89da80cc6689bef4d90cc1028249436975ffb0814618f1d93c65310e05801a9b",
    "gitBlobId": "00aea8823de8d1432e09a1c2b7cdfec1d21471c8"
  },
  {
    "path": "tokenizer_config.json",
    "bytes": 10060,
    "sha256": null,
    "gitBlobId": "cc60c3ef47c3270258a38d4ebd5428e067df3e4a"
  },
  {
    "path": "chat_template.jinja",
    "bytes": 7755,
    "sha256": null,
    "gitBlobId": "0ef09f214eaa6d9bca297988afc1454b5827b2c7"
  }
].map(file => Object.freeze(file)));
const REPO_ROOT = fileURLToPath(new URL("../../", import.meta.url));
const ASSET_ROOT = join(REPO_ROOT, ".local/vision-candidates-v1/assets/models/qwen");
const OUTPUT_ROOT = join(REPO_ROOT, ".local/vision-candidates-v1/qwen-implementation");

export function validateMetadata(metadata) {
  if (metadata.id !== MODEL_ID || metadata.sha !== MODEL_REVISION || metadata.private || metadata.gated) {
    throw new Error("Qwen pinned public model metadata identity differs");
  }
  for (const expected of FILES) {
    const actual = metadata.siblings?.find(file => file.rfilename === expected.path);
    if (!actual || actual.size !== expected.bytes || actual.blobId !== expected.gitBlobId ||
        (expected.sha256 && actual.lfs?.sha256 !== expected.sha256)) {
      throw new Error(`Qwen pinned file metadata differs: ${expected.path}`);
    }
  }
  return true;
}

export async function verifyFile(path, expected) {
  let info;
  try { info = await stat(path); }
  catch (error) { if (error.code === "ENOENT") return { valid: false, missing: true }; throw error; }
  if (!info.isFile() || info.size !== expected.bytes) return { valid: false, bytes: info.size, reason: "size_mismatch" };
  const sha256 = createHash("sha256");
  const gitBlob = createHash("sha1").update(`blob ${info.size}\0`);
  for await (const chunk of createReadStream(path)) { sha256.update(chunk); gitBlob.update(chunk); }
  const digest = sha256.digest("hex");
  const blobId = gitBlob.digest("hex");
  const valid = expected.sha256 ? digest === expected.sha256 : blobId === expected.gitBlobId;
  return { valid, bytes: info.size, sha256: digest, gitBlobId: blobId, verifiedBy: expected.sha256 ? "public_lfs_sha256" : "public_git_blob_sha1" };
}

export async function fetchPinnedAssets() {
  await mkdir(OUTPUT_ROOT, { recursive: true });
  const attempt = new Date().toISOString().replace(/[:.]/g, "-");
  const receiptPath = join(OUTPUT_ROOT, `download-${attempt}.json`);
  const temporaryRoot = join(OUTPUT_ROOT, `download-temp-${attempt}`);
  const receipt = { schemaVersion: 1, startedAt: new Date().toISOString(), modelId: MODEL_ID, modelRevision: MODEL_REVISION,
    assetRoot: ASSET_ROOT, expectedFileN: FILES.length, expectedBytes: FILES.reduce((sum,file) => sum + file.bytes,0),
    photoInputRead: false, credentialRead: false, automaticHttpRetry: false, files: [], errors: [], status: "running" };
  try {
    const url = `https://huggingface.co/api/models/${MODEL_ID}/revision/${MODEL_REVISION}?blobs=true`;
    const response = await fetch(url, { signal: AbortSignal.timeout(30000) });
    if (!response.ok) throw new Error(`Pinned model metadata HTTP ${response.status}`);
    const metadata = await response.json();
    validateMetadata(metadata);
    const metadataPath = join(OUTPUT_ROOT, `download-metadata-${attempt}.json`);
    await writeFile(metadataPath, JSON.stringify(metadata, null, 2) + "\n");
    receipt.metadataPath = metadataPath;
    receipt.metadataMatched = true;
    await mkdir(ASSET_ROOT, { recursive: true });
    await mkdir(temporaryRoot, { recursive: true });
    const queue = [...FILES];
    // Two independent streams keep memory use bounded. No hidden HTTP retries.
    await Promise.all(Array.from({ length: 2 }, async () => {
      while (queue.length && !receipt.errors.length) {
        const expected = queue.shift();
        const target = join(ASSET_ROOT, expected.path);
        const partial = join(temporaryRoot, expected.path + ".part");
        const url = `https://huggingface.co/${MODEL_ID}/resolve/${MODEL_REVISION}/${expected.path}`;
        try {
          const existing = await verifyFile(target, expected);
          if (existing.valid) {
            receipt.files.push({ path: expected.path, url, ...existing, disposition: "verified_local_reuse" });
            console.log(`Verified existing ${expected.path} (${existing.bytes} bytes)`);
            continue;
          }
          await mkdir(dirname(target), { recursive: true });
          await mkdir(dirname(partial), { recursive: true });
          const response = await fetch(url, { signal: AbortSignal.timeout(600000) });
          if (!response.ok || !response.body) throw new Error(`Model file HTTP ${response.status}`);
          await pipeline(Readable.fromWeb(response.body), createWriteStream(partial, { flags: "wx" }));
          const audit = await verifyFile(partial, expected);
          if (!audit.valid) throw new Error(`Pinned model file size/hash mismatch: ${expected.path}`);
          await rename(partial, target);
          receipt.files.push({ path: expected.path, url, ...audit, disposition: "downloaded_and_verified" });
          console.log(`Fetched and verified ${expected.path} (${audit.bytes} bytes)`);
        } catch (error) {
          let partialBytes = null;
          try { partialBytes = (await stat(partial)).size; } catch { /* Request may fail before writing. */ }
          receipt.errors.push({ path: expected.path, url, message: String(error.message), causeCode: error.cause?.code ?? error.code ?? null,
            partialPath: partialBytes === null ? null : partial, partialBytes });
        }
      }
    }));
    receipt.files.sort((a,b) => FILES.findIndex(file => file.path === a.path) - FILES.findIndex(file => file.path === b.path));
    receipt.verifiedFileN = receipt.files.length;
    receipt.verifiedBytes = receipt.files.reduce((sum,file) => sum + file.bytes,0);
    receipt.status = receipt.errors.length || receipt.verifiedFileN !== FILES.length ? "failed" : "pass";
  } catch (error) {
    receipt.status = "failed";
    receipt.errors.push({ message: String(error.message), causeCode: error.cause?.code ?? error.code ?? null });
  }
  receipt.finishedAt = new Date().toISOString();
  await writeFile(receiptPath, JSON.stringify(receipt, null, 2) + "\n");
  if (receipt.status !== "pass") throw new Error(`Qwen asset download failed; receipt ${receiptPath}`);
  console.log(`Qwen assets verified: ${receipt.verifiedFileN} files / ${receipt.verifiedBytes} bytes; ${receiptPath}`);
  return { receiptPath, ...receipt };
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  if (process.argv.length !== 2) {
    console.error("Usage: node experiments/web-vision-candidates/qwen-fetch.mjs");
    process.exitCode = 1;
  } else {
    await fetchPinnedAssets().catch(error => { console.error(error.message); process.exitCode = 1; });
  }
}
