"""Fixed full-cohort class coefficients; unknown labels never supply gradients."""

import torch
from torch import nn


def coefficients(targets, mask):
    positives, negatives = (targets * mask).sum(0), ((1 - targets) * mask).sum(0)
    if bool((positives <= 0).any() or (negatives <= 0).any()):
        raise ValueError("Two known classes required for each axis")
    # A uniform minibatch mean is an unbiased estimator of the full-cohort objective.
    factor = len(targets) / (2 * targets.shape[1])
    return {"positive": factor / positives, "negative": factor / negatives,
            "positiveWeights": (negatives / positives).clamp(0.25, 4),
            "positives": positives, "negatives": negatives, "rows": len(targets)}


def loss(logits, targets, mask, kind, fixed):
    if kind == "legacy":
        values = nn.functional.binary_cross_entropy_with_logits(logits, targets, reduction="none",
                                                               pos_weight=fixed["positiveWeights"])
        return (values * mask).sum() / mask.sum().clamp_min(1)
    if kind != "balanced":
        raise ValueError("Unknown loss kind")
    values = nn.functional.binary_cross_entropy_with_logits(logits, targets, reduction="none")
    weights = targets * fixed["positive"] + (1 - targets) * fixed["negative"]
    return (values * weights * mask).sum() / len(logits)


def validation_losses(logits, targets, mask, fixed):
    balanced = loss(logits, targets, mask, "balanced", fixed)
    unweighted = (nn.functional.binary_cross_entropy_with_logits(logits, targets, reduction="none") * mask).sum() / mask.sum().clamp_min(1)
    if not torch.isfinite(logits).all() or not torch.isfinite(balanced) or not torch.isfinite(unweighted):
        raise ValueError("Nonfinite validation logits/loss")
    return {"balancedBCE": float(balanced), "unweightedMaskedBCE": float(unweighted)}


def coefficient_record(fixed):
    return {key: value.tolist() if isinstance(value, torch.Tensor) else value for key, value in fixed.items()}
