import { behaviorV15AssetPins, behaviorV15Model } from "./behavior-v15-policy.ts";
import { deskMarginModel } from "./desk-resting-policy.ts";
import { captureJsonSnapshot } from "./transport.ts";
import type { ModelProvenance } from "@runners-high/contracts";

export type ModelAssetKey = "model" | "runtimeModule" | "runtimeLoader" | "runtimeWasm";
export interface ModelAsset { readonly url: string; readonly sha256: string; readonly byteLength: number }
export interface StudentModelManifest {
  readonly schemaVersion: 1;
  readonly manifestVersion: string;
  readonly researchOnly: true;
  readonly behavior: ModelProvenance;
  readonly provider: "wasm";
  readonly assets: Readonly<Record<ModelAssetKey, ModelAsset>>;
  readonly limits: { readonly maxImageBytes: number; readonly maxImagePixels: number; readonly prepareTimeoutMs: number; readonly inferenceTimeoutMs: number };
  readonly focus: { readonly status: "unavailable"; readonly reason: "model_unavailable" };
}
const keys = (v: unknown, names: readonly string[]): v is Record<string, unknown> => !!v && typeof v === "object" && !Array.isArray(v)
  && Reflect.ownKeys(v).length === names.length && names.every(k => Object.hasOwn(v, k));
function path(value: unknown): value is string {
  return typeof value === "string" && value.length <= 1024 && /^\/study-models\/[A-Za-z0-9._/-]+$/.test(value)
    && value.split("/").slice(1).every(p => p !== "" && p !== "." && p !== "..");
}
export function isStudyModelPath(value: unknown): value is string { return path(value); }
function knownBehavior(value: unknown) {
  return keys(value, Object.keys(behaviorV15Model)) &&
    [behaviorV15Model, deskMarginModel].some(model =>
      Object.entries(model).every(([name, expected]) => value[name] === expected));
}
export function validateStudentModelManifest(input: unknown): StudentModelManifest {
  try {
    const v = captureJsonSnapshot(input);
    if (!keys(v,["schemaVersion","manifestVersion","researchOnly","behavior","provider","assets","limits","focus"])
      || v.schemaVersion !== 1 || v.researchOnly !== true || v.provider !== "wasm"
      || typeof v.manifestVersion !== "string" || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(v.manifestVersion) || /[^A-Za-z0-9._:-]/.test(v.manifestVersion)
      || !knownBehavior(v.behavior)
      || !keys(v.assets,["model","runtimeModule","runtimeLoader","runtimeWasm"])
      || !keys(v.limits,["maxImageBytes","maxImagePixels","prepareTimeoutMs","inferenceTimeoutMs"])
      || !Object.values(v.limits).every(x => typeof x === "number" && Number.isSafeInteger(x) && x > 0)
      || (v.limits.prepareTimeoutMs as number) > 2147483647 || (v.limits.inferenceTimeoutMs as number) > 2147483647
      || !keys(v.focus,["status","reason"]) || v.focus.status !== "unavailable" || v.focus.reason !== "model_unavailable") throw Error();
    const urls = new Set<string>();
    for (const key of Object.keys(behaviorV15AssetPins) as ModelAssetKey[]) {
      const asset = v.assets[key], pin = behaviorV15AssetPins[key];
      if (!keys(asset,["url","sha256","byteLength"]) || !path(asset.url) || urls.has(asset.url)
        || asset.sha256 !== pin.sha256 || asset.byteLength !== pin.byteLength) throw Error();
      urls.add(asset.url);
    }
    return captureJsonSnapshot(v) as StudentModelManifest;
  } catch { throw new Error("invalid_model_manifest"); }
}
export function validateStudyModelUrl(value: string, origin: string): string {
  try {
    const url = new URL(value, origin);
    const rawPath=value.replace(/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\/[^/]+/, "");
    if (!path(rawPath) || url.origin !== new URL(origin).origin || url.username || url.password || url.search || url.hash || !path(url.pathname)
      || /[%\\]/.test(value)) throw Error();
    return url.href;
  } catch { throw new Error("invalid_model_manifest"); }
}
