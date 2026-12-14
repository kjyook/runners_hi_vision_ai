import { behaviorV15Model, behaviorV15PolicyJson } from "./behavior-v15-policy.ts";

// The fixed v15 desk output combines the full image, its crop and two residuals.
// Preserve the v1 decision and visibility gates, then defer only weak positives.
const margin = {
  schemaVersion: 1,
  policyVersion: "v15-desk-margin-v2",
  parentPolicyHash: behaviorV15Model.decisionPolicyHash,
  terms: [[4, 0.25], [19, 0.75], [47, 1], [53, 1]],
  minimumPositiveScore: 0.8,
  weakPositive: "unknown",
} as const;

export const deskMarginModel = Object.freeze({
  ...behaviorV15Model,
  decisionPolicyHash: "bb449be027b172d849a5e97cd287ca34f5ff1b24781ea422137c4fabdf5b434f",
});

export function decisionPolicyJson(hash: string): string {
  if (hash === behaviorV15Model.decisionPolicyHash) return behaviorV15PolicyJson;
  if (hash === deskMarginModel.decisionPolicyHash) return JSON.stringify(margin);
  throw new Error("model_error");
}

// Compare in logit space. The sigmoid score is not a calibrated probability.
const minimum = Math.log(margin.minimumPositiveScore / (1 - margin.minimumPositiveScore));
export function confirmDeskPositive(logits: readonly number[], hash: string): "yes" | "unknown" {
  if (hash === behaviorV15Model.decisionPolicyHash) return "yes";
  if (hash !== deskMarginModel.decisionPolicyHash) throw new Error("model_error");
  const f = Math.fround;
  const combined = margin.terms.reduce((sum, [index, weight]) =>
    f(sum + f(logits[index]! * weight)), 0);
  if (!Number.isFinite(combined)) throw new Error("model_error");
  return combined >= minimum ? "yes" : margin.weakPositive;
}
