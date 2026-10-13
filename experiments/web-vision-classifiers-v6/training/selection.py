"""The adopted pooled threshold rule and single ranking rule, without view gates."""

import math
from fractions import Fraction
import numpy as np

from contract import AXES, ORDER, VIEWS
from shared import core


def exact_rates(metric):
    """Branch on integer confusion counts; serialized BA values stay ordinary floats."""
    positive, negative = metric["tp"] + metric["fn"], metric["tn"] + metric["fp"]
    recall = Fraction(metric["tp"], positive) if positive else None
    specificity = Fraction(metric["tn"], negative) if negative else None
    return {"recall": recall, "specificity": specificity,
            "balancedAccuracy": (recall + specificity) / 2 if recall is not None and specificity is not None else None}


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
            confusion = {"tp": int((prediction & truth).sum()), "tn": int((~prediction & ~truth).sum()),
                         "fp": int((prediction & ~truth).sum()), "fn": int((~prediction & truth).sum())}
            exact = exact_rates(confusion)
            options.append({"threshold": threshold, "recall": recall, "specificity": specificity,
                            "balancedAccuracy": (recall + specificity) / 2, **confusion,
                            "eligible": axis_index == 0 or (exact["recall"] >= Fraction(3, 4) and exact["specificity"] >= Fraction(3, 4))})
        eligible = [row for row in options if row["eligible"]]
        best = max(eligible or options, key=lambda row: (exact_rates(row)["balancedAccuracy"],
                   -abs(Fraction(str(row["threshold"])) - Fraction(1, 2)), -Fraction(str(row["threshold"]))))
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
    rates = {axis: exact_rates(pooled[axis]) for axis in AXES}
    checks = {"allAxesTwoKnownClasses": all(row["twoClasses"] for row in calibration.values())}
    for axis in AXES[1:]:
        checks[f"{axis}.eligibleThreshold"] = calibration[axis]["eligibleGridFound"]
        for statistic in ["recall", "specificity"]:
            value = rates[axis][statistic]
            checks[f"{axis}.{statistic}>=0.75"] = value is not None and value >= Fraction(3, 4)
    behavior = [rates[axis]["balancedAccuracy"] for axis in AXES[1:]]
    mean = sum(behavior) / len(behavior) if all(value is not None for value in behavior) else None
    checks["threeBehaviorMeanBA>=0.80"] = mean is not None and mean >= Fraction(4, 5)
    for axis in AXES:
        value, reference = rates[axis]["balancedAccuracy"], exact_rates(baseline[axis])["balancedAccuracy"]
        checks[f"{axis}.BA>=R0"] = value is not None and reference is not None and value >= reference
    return {"passed": all(checks.values()), "checks": checks, "threeBehaviorMeanBA": float(mean) if mean is not None else None,
            "viewHardGate": False, "baseline": "R0 on the same new validation48"}


def rank(candidate):
    pooled, views = candidate["metrics"]["pooled"], candidate["metrics"]["views"]
    behavior = [exact_rates(pooled[axis])["balancedAccuracy"] for axis in AXES[1:]]
    pair = behavior[1:]
    supported_views = []
    for values in views.values():
        if all(values[axis]["tp"] + values[axis]["fn"] >= 4
               and values[axis]["tn"] + values[axis]["fp"] >= 4 for axis in AXES[1:]):
            supported_views.append(sum(exact_rates(values[axis])["balancedAccuracy"] for axis in AXES[1:]) / 3)
    bce = candidate["validationLoss"]["balancedBCE"]
    if not math.isfinite(bce) or any(pooled[axis]["balancedAccuracy"] is not None
                                    and not math.isfinite(pooled[axis]["balancedAccuracy"]) for axis in AXES[1:]):
        raise ValueError("Nonfinite validation ranking value")
    return (int(candidate["eligibility"]["passed"]),
            sum(pair) / len(pair) if all(value is not None for value in pair) else -1,
            min(pair) if all(value is not None for value in pair) else -1,
            min(behavior) if all(value is not None for value in behavior) else -1,
            min(supported_views) if supported_views else -1,
            sum(behavior) / len(behavior) if all(value is not None for value in behavior) else -1,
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
            "ranks": {row["modelId"]: [float(value) if isinstance(value, Fraction) else value for value in rank(row)] for row in ranked},
            "decisionArithmetic": "exact fractions from integer confusion counts for every BA branch; rank floats are reporting only",
            "criterion": "eligible; phone/reading meanBA; lower phone/reading BA; lower three-behavior BA; supported-view minimum meanBA; pooled behavior meanBA; balanced validation BCE; fixed order",
            "selectionSplit": "new v6 validation48 only"}
