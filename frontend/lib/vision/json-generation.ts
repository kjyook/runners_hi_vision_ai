import { LogitsProcessor, LogitsProcessorList, type Tensor } from "@huggingface/transformers";
import { VISION_AXES, parseVisionObservations, type ObservationValue } from "@runners-high/contracts";

const STRATEGY = "json-token-trie-v1" as const;
const VALUES = ["yes", "no", "unknown"] as const satisfies readonly ObservationValue[];

export interface VisionJsonTokenizer {
  encode(text: string, options: { add_special_tokens: false }): readonly number[];
  decode(tokens: number[], options: { skip_special_tokens: true; clean_up_tokenization_spaces: false }): string;
}

export interface VisionJsonGenerationMetadata {
  readonly strategy: typeof STRATEGY;
  readonly pathsN: 81;
  /** JSON tokens only; one additional EOS token is included in the budget check. */
  readonly minTokens: number;
  readonly maxTokens: number;
  readonly canonicalHash: string;
  readonly trieHash: string;
  readonly eosIds: readonly number[];
  readonly vocabularySize: number;
  readonly maxNewTokens: number;
}

export interface PreparedVisionJsonGeneration {
  readonly metadata: VisionJsonGenerationMetadata;
  /** Use a fresh list for each image's single generate call. */
  createProcessors(promptTokenN: number): LogitsProcessorList;
}

export class JsonGenerationError extends Error {
  constructor(readonly reasonCode: string) {
    super(reasonCode);
    this.name = "JsonGenerationError";
  }
}

interface TrieNode {
  readonly children: Map<number, TrieNode>;
  terminal: boolean;
}

function fail(reasonCode: string): never {
  throw new JsonGenerationError(reasonCode);
}

function tokenInRange(token: unknown, vocabularySize: number): token is number {
  return typeof token === "number" && Number.isSafeInteger(token) && token >= 0 && token < vocabularySize;
}

function canonicalCandidates(): string[] {
  if (VISION_AXES.length !== 4 || new Set(VISION_AXES).size !== 4) fail("json_constraint_schema_invalid");
  const candidates: string[] = [];
  for (const person of VALUES) for (const head of VALUES) for (const phone of VALUES) for (const reading of VALUES) {
    const values = [person, head, phone, reading];
    const candidate = JSON.stringify(Object.fromEntries(VISION_AXES.map((axis, index) => [axis, values[index]])));
    if (!parseVisionObservations(candidate)) fail("json_constraint_schema_invalid");
    candidates.push(candidate);
  }
  if (candidates.length !== 81 || new Set(candidates).size !== 81) fail("json_constraint_schema_invalid");
  return candidates;
}

async function sha256(text: string): Promise<string> {
  if (!globalThis.crypto?.subtle) fail("json_constraint_webcrypto_unavailable");
  try {
    const digest = await globalThis.crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
    if (!(digest instanceof ArrayBuffer) || digest.byteLength !== 32) fail("json_constraint_hash_failed");
    return [...new Uint8Array(digest)].map(value => value.toString(16).padStart(2, "0")).join("");
  } catch { return fail("json_constraint_hash_failed"); }
}

class JsonTrieProcessor extends LogitsProcessor {
  private prompt: readonly bigint[] | null = null;
  private previousGeneratedN = -1;
  private terminalVisited = false;

  constructor(private readonly root: TrieNode, private readonly promptTokenN: number, private readonly metadata: VisionJsonGenerationMetadata) {
    super();
  }

  _call(inputIds: bigint[][], logits: Tensor): Tensor {
    if (!Array.isArray(inputIds) || inputIds.length !== 1 || !Array.isArray(inputIds[0])) fail("json_constraint_input_shape_invalid");
    const ids = inputIds[0];
    if (ids.length < this.promptTokenN || this.terminalVisited) fail("json_constraint_prefix_invalid");
    for (const id of ids) if (typeof id !== "bigint" || id < 0n || id >= BigInt(this.metadata.vocabularySize)) fail("json_constraint_input_token_invalid");
    const generatedN = ids.length - this.promptTokenN;
    if (generatedN !== this.previousGeneratedN + 1) fail("json_constraint_generation_order_invalid");
    if (this.prompt === null) this.prompt = ids.slice(0, this.promptTokenN);
    else if (this.prompt.some((token, index) => token !== ids[index])) fail("json_constraint_prompt_changed");

    if (!logits || logits.type !== "float32" || !(logits.data instanceof Float32Array)
      || !Array.isArray(logits.dims) || logits.dims.length !== 2
      || logits.dims[0] !== 1 || logits.dims[1] !== this.metadata.vocabularySize
      || logits.data.length !== this.metadata.vocabularySize) fail("json_constraint_logits_shape_invalid");
    const data = logits.data;
    for (const score of data) if (Number.isNaN(score) || score === Infinity) fail("json_constraint_score_non_finite");

    let node = this.root;
    for (const token of ids.slice(this.promptTokenN)) {
      const child = node.children.get(Number(token));
      if (!child) fail("json_constraint_prefix_invalid");
      node = child;
    }
    const allowed = node.terminal ? this.metadata.eosIds : [...node.children.keys()];
    if (allowed.length === 0) fail("json_constraint_allowed_tokens_empty");
    const saved = allowed.map(token => {
      if (!tokenInRange(token, this.metadata.vocabularySize)) fail("json_constraint_allowed_token_invalid");
      return [token, data[token]!] as const;
    });
    if (!saved.some(([, score]) => Number.isFinite(score))) fail("json_constraint_no_finite_token");

    // Syntax is constrained; allowed value scores are neither replaced nor biased.
    data.fill(-Infinity);
    for (const [token, score] of saved) data[token] = score;
    this.previousGeneratedN = generatedN;
    this.terminalVisited = node.terminal;
    return logits;
  }
}

/** Prepare token paths once from the loaded tokenizer and effective generation EOS. */
export async function prepareVisionJsonGeneration(
  tokenizer: VisionJsonTokenizer | null | undefined,
  eosTokenIds: number | readonly number[] | null | undefined,
  maxNewTokens: number,
  vocabularySize: number,
): Promise<PreparedVisionJsonGeneration> {
  if (!Number.isSafeInteger(vocabularySize) || vocabularySize < 1) fail("json_constraint_vocabulary_invalid");
  if (!Number.isSafeInteger(maxNewTokens) || maxNewTokens < 1) fail("json_constraint_token_budget_invalid");
  if (!tokenizer || typeof tokenizer.encode !== "function" || typeof tokenizer.decode !== "function") fail("json_constraint_tokenizer_unavailable");
  const eosIds = typeof eosTokenIds === "number" ? [eosTokenIds] : Array.isArray(eosTokenIds) ? [...eosTokenIds] : [];
  if (!eosIds.length || eosIds.some(token => !tokenInRange(token, vocabularySize)) || new Set(eosIds).size !== eosIds.length) fail("json_constraint_eos_invalid");
  const candidates = canonicalCandidates();
  const paths: number[][] = [];
  const uniquePaths = new Set<string>();
  const root: TrieNode = { children: new Map(), terminal: false };
  for (const candidate of candidates) {
    let encoded: readonly number[];
    try { encoded = tokenizer.encode(candidate, { add_special_tokens: false }); }
    catch { return fail("json_constraint_tokenizer_encode_failed"); }
    if (!Array.isArray(encoded) || !encoded.length) fail("json_constraint_tokenizer_tokens_invalid");
    for (const token of encoded) if (!tokenInRange(token, vocabularySize)) fail("json_constraint_tokenizer_tokens_invalid");
    const path = [...encoded];
    if (path.some(token => eosIds.includes(token))) fail("json_constraint_eos_inside_json");
    if (path.length + 1 > maxNewTokens) fail("json_constraint_token_budget_exceeded");
    const key = JSON.stringify(path);
    if (uniquePaths.has(key)) fail("json_constraint_token_path_duplicate");
    uniquePaths.add(key);
    let decoded: string;
    try { decoded = tokenizer.decode([...path], { skip_special_tokens: true, clean_up_tokenization_spaces: false }); }
    catch { return fail("json_constraint_tokenizer_decode_failed"); }
    if (decoded !== candidate) fail("json_constraint_roundtrip_mismatch");
    paths.push(path);
    let node = root;
    for (const token of path) {
      if (node.terminal) fail("json_constraint_token_path_prefix_collision");
      let child = node.children.get(token);
      if (!child) { child = { children: new Map(), terminal: false }; node.children.set(token, child); }
      node = child;
    }
    if (node.children.size) fail("json_constraint_token_path_prefix_collision");
    node.terminal = true;
  }
  if (uniquePaths.size !== 81) fail("json_constraint_token_path_count_invalid");
  const [canonicalHash, trieHash] = await Promise.all([
    sha256(JSON.stringify(candidates)),
    sha256(JSON.stringify({ axes: VISION_AXES, values: VALUES, paths, eosIds })),
  ]);
  const metadata: VisionJsonGenerationMetadata = Object.freeze({
    strategy: STRATEGY, pathsN: 81, minTokens: Math.min(...paths.map(path => path.length)),
    maxTokens: Math.max(...paths.map(path => path.length)), canonicalHash, trieHash,
    eosIds: Object.freeze(eosIds), vocabularySize, maxNewTokens,
  });
  return Object.freeze({
    metadata,
    createProcessors(promptTokenN: number): LogitsProcessorList {
      if (!Number.isSafeInteger(promptTokenN) || promptTokenN < 1) fail("json_constraint_prompt_length_invalid");
      const processors = new LogitsProcessorList();
      processors.push(new JsonTrieProcessor(root, promptTokenN, metadata));
      return processors;
    },
  });
}
