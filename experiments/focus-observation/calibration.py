"""Calibrate observability and conditional study evidence separately.

The no/yes/unknown class order is fixed. All fitting is calibration-only;
group-held-out diagnostics choose whether to use each correction. These
diagnostics are model selection, never independent final-test evidence.
"""
from __future__ import annotations

import numpy as np


def validate_probabilities(probs):
    p = np.asarray(probs, dtype=np.float64)
    if p.ndim != 2 or p.shape[1] != 3 or not np.isfinite(p).all():
        raise ValueError("Expected finite N x 3 probabilities")
    if (p < 0).any() or (p > 1).any() or not np.allclose(p.sum(1), 1., atol=1e-6, rtol=0):
        raise ValueError("Probabilities must be nonnegative and sum to one")
    # Float32 softmax can sum to 1+epsilon. Normalize only after validating
    # the small rounding tolerance; do not accept arbitrary invalid vectors.
    return p/p.sum(1, keepdims=True)


def binary_temperature(p, temperature):
    if not np.isfinite(temperature) or temperature <= 0:
        raise ValueError("Temperature must be finite and positive")
    p = np.asarray(p, dtype=np.float64)
    if not np.isfinite(p).all() or (p < 0).any() or (p > 1).any():
        raise ValueError("Expected finite probabilities in [0, 1]")
    if temperature == 1.:
        return p.copy()
    clipped = np.clip(p, 1e-15, 1-1e-15)
    margin = (np.log(clipped)-np.log1p(-clipped))/temperature
    result = np.exp(-np.logaddexp(0., -margin))
    return np.where(p == 0, 0., np.where(p == 1, 1., result))


def decompose(probs):
    p = validate_probabilities(probs)
    known = p[:, :2].sum(1)
    # When known mass is zero, this conditional probability is undefined.
    # .5 is internal only: recomposition keeps all mass on unknown.
    q = np.divide(p[:, 1], known, out=np.full(len(p), .5), where=known > 0)
    return known, q


def _fit_binary(p, truth):
    grid = np.unique(np.append(np.geomspace(.5, 3., 71), 1.))
    # Prefer identity (then the closest correction) for equal losses.
    losses = [(float(np.mean((binary_temperature(p, t)-truth)**2)), abs(float(np.log(t))), float(t))
              for t in grid]
    return min(losses)[2]


def fit_component(p, truth, groups, minimum_per_class=10, minimum_groups=4):
    p, truth = np.asarray(p, dtype=np.float64), np.asarray(truth, dtype=np.int64)
    groups = np.asarray(groups, dtype=str)
    if not (p.ndim == truth.ndim == groups.ndim == 1 and len(p) == len(truth) == len(groups)):
        raise ValueError("Probability, truth and group vectors must have equal lengths")
    binary_temperature(p, 1.)
    if not np.isin(truth, [0, 1]).all():
        raise ValueError("Binary calibration labels must be 0 or 1")
    unique = np.unique(groups)
    counts = [int((truth == label).sum()) for label in (0, 1)]
    result = {"temperature": 1., "method": "identity", "fitRows": len(p),
              "classCounts": counts, "groups": len(unique),
              "minimumPerClass": minimum_per_class, "minimumGroups": minimum_groups,
              "scope": "Calibration-only selection; independent final test still required."}
    if min(counts) < minimum_per_class or len(unique) < minimum_groups:
        return {**result, "reason": "insufficient_calibration_support"}
    corrected = np.empty_like(p)
    folds = []
    for group in unique:
        held = groups == group
        fit = ~held
        if len(np.unique(truth[fit])) != 2:
            return {**result, "reason": "group_fold_missing_binary_class"}
        t = _fit_binary(p[fit], truth[fit])
        corrected[held] = binary_temperature(p[held], t)
        folds.append({"heldGroup": str(group), "fitGroups": unique[unique != group].tolist(),
                      "fitRows": int(fit.sum()), "heldRows": int(held.sum()), "temperature": t,
                      "rawBrier": float(np.mean((p[held]-truth[held])**2)),
                      "correctedBrier": float(np.mean((corrected[held]-truth[held])**2))})
    raw = float(np.mean((p-truth)**2))
    oof = float(np.mean((corrected-truth)**2))
    group_raw = float(np.mean([r["rawBrier"] for r in folds]))
    group_oof = float(np.mean([r["correctedBrier"] for r in folds]))
    selected = oof < raw-1e-8 and group_oof < group_raw-1e-8
    t = _fit_binary(p, truth) if selected else 1.
    return {**result, "temperature": t, "method": "binary_temperature" if selected else "identity",
            "reason": "group_oof_brier_improved" if selected else "group_oof_no_improvement",
            "rawBrier": raw, "oofBrier": oof, "rawGroupMeanBrier": group_raw,
            "oofGroupMeanBrier": group_oof, "fitBrier": float(np.mean((binary_temperature(p, t)-truth)**2)),
            "folds": folds}


def fit_factorized(probs, truth, groups):
    known, q = decompose(probs)
    truth = np.asarray(truth)
    groups = np.asarray(groups)
    if truth.ndim != 1 or groups.ndim != 1 or len(truth) != len(known) or len(groups) != len(known):
        raise ValueError("Calibration labels/groups length mismatch")
    if not np.isin(truth, [0, 1, 2]).all():
        raise ValueError("Invalid no/yes/unknown label")
    mask = truth != 2
    conditional_mask = mask & (known > 0)
    return {"method": "factorized-temperature-v1", "classOrder": ["no", "yes", "unknown"],
            "known": fit_component(known, mask.astype(int), groups),
            "undefinedConditionalRows": int((mask & (known == 0)).sum()),
            "studyGivenKnown": fit_component(q[conditional_mask], truth[conditional_mask], groups[conditional_mask])}


def apply_factorized(probs, calibration):
    known, q = decompose(probs)
    known = binary_temperature(known, calibration["known"]["temperature"])
    q = binary_temperature(q, calibration["studyGivenKnown"]["temperature"])
    return np.column_stack((known*(1-q), known*q, 1-known))
