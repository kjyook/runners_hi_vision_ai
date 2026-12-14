import { isFiveFactorObservation, studyFactorKeys, type FiveFactorObservation } from "@runners-high/contracts";
import { preprocessRasterRgba } from "./model-vendor/web-vision-classifiers-v6/web/common.mjs";
import { cropRgba } from "./model-vendor/web-vision-classifiers-v8/web/decisions.mjs";
import { variants } from "./model-vendor/web-vision-classifiers-v15/web/decisions.mjs";
import { confirmDeskPositive } from "./desk-resting-policy.ts";
import { behaviorV15PolicyJson, behaviorV15Model } from "./behavior-v15-policy.ts";
const config: unknown = JSON.parse(behaviorV15PolicyJson).config;
export function behaviorRaster(rgba: Uint8Array | Uint8ClampedArray, width: number, height: number): { images: Float32Array; details: Float32Array } {
  if (!Number.isSafeInteger(width) || !Number.isSafeInteger(height) || width < 2 || height < 1 || rgba.length !== width * height * 4) throw new Error("unsupported_input");
  const detail = cropRgba(rgba,width,height);
  return { images: preprocessRasterRgba(rgba,width,height).data, details: preprocessRasterRgba(detail.rgba,detail.width,detail.height).data };
}
export function behaviorFactors(input: readonly number[] | Float32Array, policyHash = behaviorV15Model.decisionPolicyHash): FiveFactorObservation {
  const logits = Array.from(input);
  if (logits.length !== 68 || !logits.every(Number.isFinite)) throw new Error("model_error");
  const selected = variants(logits,config)["v15-spatial-repair"];
  const result = Object.fromEntries(studyFactorKeys.map(key => [key,selected?.[key]]));
  if (result.desk_resting === "yes") result.desk_resting = confirmDeskPositive(logits, policyHash);
  if (!isFiveFactorObservation(result)) throw new Error("model_error");
  return Object.freeze(result) as FiveFactorObservation;
}
