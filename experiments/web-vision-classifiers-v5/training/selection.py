"""The adopted pooled threshold rule and single ranking rule, without view gates."""

import math
import numpy as np

from contract import AXES, ORDER, VIEWS
from shared import core


def choose_thresholds(logits, samples):
    if not samples or any(row["split"] != "validation" for row in samples):
        raise ValueError("Threshold selection requires new validation only")
    if np.asarray(logits).shape != (len(samples), len(AXES)) or not np.isfinite(logits).all():
        raise ValueError("Invalid validation logits")
    scores, thresholds, details = core.sigmoid(logits), {}, {}
    for axis_index, axis in enumerate(AXES):
        known = np.array([row["labels"][axis] != "unknown" for row in samples])
        truth = np.array([row["labels"][axis] == "yes" for row in samples])[known]
        if not len(truth) or truth.all() or not truth.any():
            thresholds[axis] = 0.5
            details[axis] = {"twoClasses": False, "eligibleGridFound": False, "selectedThreshold": 0.5,
                             "reason": "two known classes unavailable", "grid": []}
            continue
        options = []
        for index in range(33):
            threshold = round(0.1 + 0.025 * index, 3)
            prediction = scores[known, axis_index] >= threshold
            recall, specificity = float(prediction[truth].mean()), float((~prediction[~truth]).mean())
            options.append({"threshold": threshold, "recall": recall, "specificity": specificity,
                            "balancedAccuracy": (recall + specificity) / 2,
                            "eligible": axis_index == 0 or (recall >= 0.75 and specificity >= 0.75)})
        eligible = [row for row in options if row["eligible"]]
        best = max(eligible or options, key=lambda row: (row["balancedAccuracy"],
                   -round(abs(row["threshold"] - 0.5), 12), -row["threshold"]))
        thresholds[axis] = best["threshold"]
        details[axis] = {"twoClasses": True, "eligibleGridFound": bool(eligible),
                         "selectedThreshold": best["threshold"], "grid": options,
                         "tieBreak": "highest pooled BA, closest to 0.5, then lower threshold"}
    return thresholds, details


def measure(logits, samples, thresholds):
    views = {}
    for view in VIEWS:
        indices = [i for i, row in enumerate(samples) if row.get("viewCategory") == view]
        if indices:
            views[view] = core.metrics(logits[indices], [samples[i] for i in indices], thresholds)
    return {"pooled": core.metrics(logits, samples, thresholds), "views": views,
            "families": core.group_metrics(logits, samples, thresholds)}


def eligibility(metrics, baseline, calibration):
    pooled = metrics["pooled"]
    checks = {"allAxesTwoKnownClasses": all(row["twoClasses"] for row in calibration.values())}
    for axis in AXES[1:]:
        checks[f"{axis}.eligibleThreshold"] = calibration[axis]["eligibleGridFound"]
        for statistic in ["recall", "specificity"]:
            value = pooled[axis][statistic]
            checks[f"{axis}.{statistic}>=0.75"] = value is not None and value >= 0.75
    behavior = [pooled[axis]["balancedAccuracy"] for axis in AXES[1:]]
    mean = float(np.mean(behavior)) if all(value is not None for value in behavior) else None
    checks["threeBehaviorMeanBA>=0.80"] = mean is not None and mean >= 0.80
    for axis in [AXES[0], AXES[3]]:
        value, reference = pooled[axis]["balancedAccuracy"], baseline[axis]["balancedAccuracy"]
        checks[f"{axis}.BA>=R0"] = value is not None and reference is not None and value >= reference
    return {"passed": all(checks.values()), "checks": checks, "threeBehaviorMeanBA": mean,
            "viewHardGate": False, "baseline": "R0 on the same new validation48"}


def rank(candidate):
    pooled, views = candidate["metrics"]["pooled"], candidate["metrics"]["views"]
    behavior = [pooled[axis]["balancedAccuracy"] for axis in AXES[1:]]
    pair = behavior[:2]
    supported_views = []
    for values in views.values():
        if all(values[axis]["tp"] + values[axis]["fn"] >= 4
               and values[axis]["tn"] + values[axis]["fp"] >= 4 for axis in AXES[1:]):
            supported_views.append(float(np.mean([values[axis]["balancedAccuracy"] for axis in AXES[1:]])))
    bce = candidate["validationLoss"]["balancedBCE"]
    if not math.isfinite(bce) or any(value is not None and not math.isfinite(value) for value in behavior):
        raise ValueError("Nonfinite validation ranking value")
    return (int(candidate["eligibility"]["passed"]),
            float(np.mean(pair)) if all(value is not None for value in pair) else -1,
            min(pair) if all(value is not None for value in pair) else -1,
            min(supported_views) if supported_views else -1,
            float(np.mean(behavior)) if all(value is not None for value in behavior) else -1,
            -bce, -ORDER.index(candidate["slot"]))


def select(candidates, expected_slots=None):
    slots = [row["slot"] for row in candidates]
    if len(set(slots)) != len(slots) or not candidates:
        raise ValueError("Empty or duplicate candidate set")
    if expected_slots is not None and set(slots) != set(expected_slots):
        raise ValueError("Unexpected candidate set")
    ranked = sorted(candidates, key=rank, reverse=True)
    eligible = [row for row in ranked if row["eligibility"]["passed"]]
    best = eligible[0] if eligible else None
    report = best or ranked[0]
    return {"selectedModelId": best["modelId"] if best else None, "reportModelId": report["modelId"],
            "selectedSlot": best["slot"] if best else None, "reportSlot": report["slot"],
            "reportOnly": best is None, "selectionAvailable": best is not None,
            "rankedModelIds": [row["modelId"] for row in ranked],
            "eligibleModelIds": [row["modelId"] for row in eligible],
            "ranks": {row["modelId"]: list(rank(row)) for row in ranked},
            "criterion": "eligible; head/phone meanBA; lower head/phone BA; supported-view minimum meanBA; pooled behavior meanBA; balanced validation BCE; fixed order",
            "selectionSplit": "new v5 validation48 only"}
