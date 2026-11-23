"""Train an independent visual-support classifier; never update the legacy model.

Development labels must come from pixel review. Existing behavior predictions
are optional fusion inputs, never training targets. Unknown is a distinct class.
"""
from __future__ import annotations

import argparse
import copy
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import random
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from features import BASE, read, sha, verify_unchanged, write
from calibration import apply_factorized, fit_factorized

CLASSES = ("no", "yes", "unknown")
AXES = ("person_visible", "head_down", "phone_interaction", "reading_or_writing", "desk_resting")
SPLITS = ("train", "model-selection", "calibration")
CLASS_WEIGHTING = ("balanced", "none")


def seed_all(seed):
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)


def load_data(label_path, inventory_path, cache):
    labels = read(label_path)
    inventory = read(inventory_path)
    index = read(cache / "index.json")
    if sha(cache / "features.npy") != index["featuresSha256"]:
        raise ValueError("Feature cache checksum mismatch")
    if sha(cache / "a-logits.npy") != index["aLogitsSha256"]:
        raise ValueError("Legacy logits checksum mismatch")
    by_id = {r["sampleId"]: r for r in index["rows"]}
    by_inventory = {r["sampleId"]: r for r in inventory["samples"]}
    all_features = np.load(cache / "features.npy", allow_pickle=False)
    if all_features.ndim != 2 or all_features.shape != (len(index["rows"]), index.get("featureDimension")):
        raise ValueError("Feature cache/index dimensions mismatch")
    rows, used = [], set()
    for label in labels["samples"]:
        sid = label["sampleId"]
        if sid in used:
            raise ValueError(f"Duplicate reviewed sample: {sid}")
        used.add(sid)
        truth = label.get("study_visual_support")
        if truth not in CLASSES or not label.get("reason"):
            raise ValueError(f"Missing reviewed label/reason: {sid}")
        source, cached = by_inventory[sid], by_id[sid]
        if source["sha256"] != cached["sha256"]:
            raise ValueError(f"Image/inventory/cache mismatch: {sid}")
        for field in ("sha256", "componentId", "groupId", "boardSha256"):
            if field in label and label[field] != source.get(field):
                raise ValueError(f"Reviewed label source identity mismatch: {sid}/{field}")
        if source["split"] not in SPLITS or label.get("split", source["split"]) != source["split"]:
            raise ValueError(f"Split mismatch or forbidden final-test label: {sid}")
        if source.get("exposure", {}).get("eligibleForIndependentFinalTest") is True:
            raise ValueError("This development trainer cannot consume independent final-test labels")
        rows.append({**cached, "split": source["split"], "componentId": source["componentId"],
                     "study_visual_support": truth, "reason": label["reason"], "review": label})
    validate_partitions(rows)
    x = torch.from_numpy(np.stack([all_features[r["index"]] for r in rows]).astype(np.float32))
    y = torch.tensor([CLASSES.index(r["study_visual_support"]) for r in rows], dtype=torch.long)
    if not torch.isfinite(x).all():
        raise ValueError("Non-finite feature")
    return x, y, rows


def validate_partitions(rows):
    components = {}
    identities = {}
    for row in rows:
        split = row["split"]
        if split not in SPLITS:
            raise ValueError(f"Unexpected split: {split}")
        key = row["componentId"]
        if key in components and components[key] != split:
            raise ValueError(f"Connected component leakage: {key}")
        components[key] = split
        for field in ("sha256", "boardSha256", "groupId"):
            if row.get(field):
                identity = (field, row[field])
                if identity in identities and identities[identity] != split:
                    raise ValueError(f"Source lineage leakage: {identity}")
                identities[identity] = split
    for split in SPLITS:
        if not any(row["split"] == split for row in rows):
            raise ValueError(f"No reviewed samples in {split}")


class Head(nn.Module):
    def __init__(self, inputs, hidden=0):
        super().__init__()
        self.register_buffer("mean", torch.zeros(inputs))
        self.register_buffer("scale", torch.ones(inputs))
        self.layers = nn.Linear(inputs, 3) if not hidden else nn.Sequential(nn.Linear(inputs, hidden), nn.ReLU(), nn.Linear(hidden, 3))

    def normalize_from(self, x):
        self.mean.copy_(x.mean(0))
        self.scale.copy_(x.std(0, unbiased=False).clamp_min(.1))

    def forward(self, x):
        return self.layers(((x-self.mean)/self.scale).clamp(-8, 8))


def training_class_weights(y, mode="balanced"):
    if mode not in CLASS_WEIGHTING:
        raise ValueError(f"Unsupported class weighting: {mode}")
    if set(y.tolist()) != {0, 1, 2}:
        raise ValueError("Training fold requires observed no, yes, and unknown examples")
    if mode == "none":
        return None
    counts = torch.bincount(y, minlength=3).float()
    return len(y) / (3*counts)


def fit_head(x, y, vx, vy, hidden, epochs, seed, weight_decay=.03, class_weighting="balanced"):
    weights = training_class_weights(y, class_weighting)
    seed_all(seed)
    model = Head(x.shape[1], hidden)
    model.normalize_from(x)
    opt = torch.optim.AdamW(model.parameters(), lr=.002, weight_decay=weight_decay)
    best, best_state, best_epoch, history = float("inf"), None, 0, []
    for epoch in range(epochs + 1):
        if epoch:
            model.train()
            opt.zero_grad()
            loss = F.cross_entropy(model(x), y, weight=weights)
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 2.)
            opt.step()
        model.eval()
        with torch.no_grad():
            train_loss = float(F.cross_entropy(model(x), y))
            validation_loss = float(F.cross_entropy(model(vx), vy))
        if validation_loss < best - 1e-6:
            best, best_epoch, best_state = validation_loss, epoch, copy.deepcopy(model.state_dict())
        history.append({"epoch": epoch, "trainLoss": train_loss, "selectionLoss": validation_loss})
        if epoch-best_epoch >= 80:
            break
    model.load_state_dict(best_state)
    return model.eval(), {"hidden": hidden, "epochsRun": len(history)-1, "selectedEpoch": best_epoch,
                          "selectionLoss": best, "history": history, "weightDecay": weight_decay,
                          "classWeighting": class_weighting,
                          "classWeights": None if weights is None else weights.tolist(),
                          "trainingClassCounts": torch.bincount(y, minlength=3).tolist(),
                          "reportedLoss": "unweighted cross-entropy; optimization uses classWeighting"}


def probability(logits, temperature=1.):
    return torch.softmax(logits / temperature, dim=1).detach().numpy()


def fit_temperature(logits, truth):
    # Scalar grid is intentionally small and stable on limited calibration data.
    temperatures = np.geomspace(.2, 5., 121)
    losses = [float(F.cross_entropy(logits/float(t), truth)) for t in temperatures]
    i = int(np.argmin(losses))
    return float(temperatures[i]), {"temperature": float(temperatures[i]), "calibrationNll": losses[i],
                                   "rawCalibrationNll": float(F.cross_entropy(logits, truth)), "fitRows": len(truth)}


def predictions(probs, threshold, accept_mask=None):
    probs = np.asarray(probs, dtype=np.float64)
    winner = probs.argmax(1)
    accepted = (winner != 2) & (probs.max(1) >= threshold)
    if accept_mask is not None:
        accept_mask = np.asarray(accept_mask)
        if accept_mask.shape != (len(probs),) or accept_mask.dtype != np.bool_:
            raise ValueError("Acceptance mask must have one boolean per prediction")
        accepted &= accept_mask
    return np.where(accepted, winner, 2)


def wilson(success, total):
    if not total:
        return None
    z, p = 1.959963984540054, success/total
    denominator = 1+z*z/total
    center = (p+z*z/(2*total))/denominator
    half = z*np.sqrt(p*(1-p)/total+z*z/(4*total*total))/denominator
    return [float(center-half), float(center+half)]


def metrics(probs, truth, threshold=.5, accept_mask=None):
    truth = np.asarray(truth)
    # A deferral policy changes returned decisions, never probability diagnostics.
    # Brier/ECE still use every known-truth row, including deferred observations.
    pred = predictions(probs, threshold, accept_mask)
    known, unknown = truth != 2, truth == 2
    accepted = pred != 2
    scored = known & accepted
    positive = pred == 1
    confusion = np.zeros((3, 3), dtype=int)
    for t, p in zip(truth, pred):
        confusion[t, p] += 1
    def ratio(n, d):
        return None if d == 0 else float(n/d)
    known_n, scored_n = int(known.sum()), int(scored.sum())
    correct, pos_n = int(((truth == pred) & scored).sum()), int(positive.sum())
    pos_correct = int((positive & (truth == 1)).sum())
    rejected_unknown = int((unknown & ~accepted).sum())
    mass = probs[:, :2].sum(1)
    q = np.divide(probs[:, 1], mass, out=np.full(len(probs), np.nan), where=mass > 0)
    q_known = known & np.isfinite(q)
    q_n = int(q_known.sum())
    bins, ece = [], 0.
    for left in np.arange(0, 1, .1):
        mask = q_known & (q >= left) & ((q < left+.1) if left < .9 else (q <= 1))
        n = int(mask.sum())
        if n:
            observed, estimated = float((truth[mask] == 1).mean()), float(q[mask].mean())
            ece += n/max(q_n, 1)*abs(observed-estimated)
            bins.append({"lower": float(left), "n": n, "prediction": estimated, "observedPositive": observed})
    return {"n": len(truth), "known": known_n, "unknown": int(unknown.sum()),
            "coverageOnKnown": ratio(scored_n, known_n), "selectedKnown": scored_n,
            "selectiveAccuracy": ratio(correct, scored_n), "selectiveAccuracy95CI": wilson(correct, scored_n),
            "positivePrecision": ratio(pos_correct, pos_n), "positivePredictions": pos_n,
            "positivePrecision95CI": wilson(pos_correct, pos_n),
            "unknownRecall": ratio(rejected_unknown, int(unknown.sum())),
            "unknownRecall95CI": wilson(rejected_unknown, int(unknown.sum())),
            "confusionTruthRowsPredictionColumns": confusion.tolist(), "classOrder": list(CLASSES),
            "knownBinaryRows": q_n, "knownBinaryUndefinedRows": known_n-q_n,
            "knownBinaryBrier": None if not q_n else float(np.mean((q[q_known]-(truth[q_known] == 1))**2)),
            "knownBinaryEce10": None if not q_n else ece, "reliabilityBins": bins,
            "knownProbabilityBrier": None if not len(truth) else float(np.mean((probs[:, :2].sum(1)-known)**2)),
            "multiclassBrier": None if not len(truth) else float(np.mean(np.sum((probs-np.eye(3)[truth])**2, axis=1)))}


def choose_threshold(probs, truth, accept_mask=None):
    # Gate selection uses only calibration, never model-selection or final-test.
    probs = np.asarray(probs, dtype=np.float64)
    choices = []
    confidence = np.unique(probs.max(1))
    # Include every acceptance boundary, including >.99. A coarse grid can
    # unnecessarily reject all photos when the workable gate lies at .999x.
    thresholds = np.unique(np.concatenate(([0., 1.01], confidence, np.nextafter(confidence, np.inf))))
    for threshold in thresholds:
        m = metrics(probs, truth, float(threshold), accept_mask)
        feasible = (m["unknownRecall"] is not None and m["unknownRecall"] >= .95
                    and m["positivePrecision"] is not None and m["positivePrecision"] >= .95
                    and m["selectiveAccuracy"] is not None and m["selectiveAccuracy"] >= .90)
        choices.append({"threshold": float(threshold), "feasible": feasible, "metrics": m})
    feasible = [c for c in choices if c["feasible"]]
    chosen = (max(feasible, key=lambda c: c["metrics"]["coverageOnKnown"] or 0) if feasible else
              {"threshold": 1.01, "feasible": False, "metrics": metrics(probs, truth, 1.01, accept_mask)})
    return chosen["threshold"], {"targetFeasibleOnCalibration": bool(feasible), "selected": chosen,
                                  "warning": "Calibration fit statistics are not independent quality evidence."}


def subgroup_metrics(probs, truth, rows, threshold):
    conditions = {}
    for i, row in enumerate(rows):
        review = row["review"]
        tags = list(review.get("partialBodyConditions", []))
        if not tags:
            tags = ["conditions_not_annotated"]
        if review.get("applicable") is False:
            tags.append("not_applicable")
        for tag in set(tags):
            conditions.setdefault(tag, []).append(i)
    return {tag: {"groups": len({rows[i]["componentId"] for i in indices}),
                  "metrics": metrics(probs[indices], truth[indices], threshold),
                  "scope": "Development subgroup only; no independent test claim"}
            for tag, indices in sorted(conditions.items())}


def legacy_encoding(rows):
    result = np.zeros((len(rows), 15), dtype=np.float32)
    for i, row in enumerate(rows):
        for j, axis in enumerate(AXES):
            result[i, j*3+CLASSES.index(row["aPredictions"][axis])] = 1.
    return torch.from_numpy(result)


def group_folds(rows, indices, k):
    groups = sorted({rows[i]["componentId"] for i in indices}, key=lambda value: hashlib.sha256(value.encode()).hexdigest())
    if len(groups) < k:
        raise ValueError(f"Need at least {k} independent training groups for OOF fusion")
    assignment = {group: j % k for j, group in enumerate(groups)}
    return [[i for i in indices if assignment[rows[i]["componentId"]] == fold] for fold in range(k)]


def development_eligibility(selected, identity):
    """Assess point-estimate gates on model-selection only, retaining denominators.

    Small samples are flagged independently: passing these development gates is
    not an independent or operational quality claim. Undefined metrics never pass.
    """
    counts = {key: int(selected.get(key, 0)) for key in
              ("n", "known", "unknown", "selectedKnown", "positivePredictions",
               "knownBinaryRows", "knownBinaryUndefinedRows")}
    checks = {}

    def add(name, value, target, denominator, comparison, extra_valid=True, invalid_reason=None):
        finite = value is not None and bool(np.isfinite(value))
        target_finite = target is not None and bool(np.isfinite(target))
        valid = finite and target_finite and denominator > 0 and extra_valid
        passed = bool(valid and (value >= target if comparison == ">=" else value <= target))
        reason = ("met" if passed else invalid_reason if not extra_valid else
                  "undefined_or_non_finite_metric" if not finite or not target_finite else
                  "empty_denominator" if denominator <= 0 else "target_not_met")
        checks[name] = {"value": float(value) if finite else None,
                        "target": float(target) if target_finite else None,
                        "comparison": comparison, "denominator": denominator,
                        "passed": passed, "reason": reason}

    add("knownSelectiveAccuracy", selected.get("selectiveAccuracy"), .90, counts["selectedKnown"], ">=")
    add("positivePrecision", selected.get("positivePrecision"), .95, counts["positivePredictions"], ">=")
    add("unknownRecall", selected.get("unknownRecall"), .95, counts["unknown"], ">=")
    add("knownCoverage", selected.get("coverageOnKnown"), .80, counts["known"], ">=")
    reference = identity.get("knownBinaryBrier")
    target = None if reference is None or not np.isfinite(reference) else float(reference)+1e-8
    complete_q = (counts["knownBinaryRows"] == counts["known"] and counts["knownBinaryUndefinedRows"] == 0)
    matched_reference = (identity.get("knownBinaryRows") == counts["known"] and
                         identity.get("knownBinaryUndefinedRows") == 0 and identity.get("known") == counts["known"])
    add("knownBrierNonRegression", selected.get("knownBinaryBrier"), target, counts["knownBinaryRows"], "<=",
        complete_q and matched_reference, "undefined_or_mismatched_known_probability_population")
    add("knownEce10", selected.get("knownBinaryEce10"), .05, counts["knownBinaryRows"], "<=",
        complete_q, "undefined_known_probability_rows")
    insufficient = {name: check["denominator"] for name, check in checks.items() if check["denominator"] < 50}
    failed = [name for name, check in checks.items() if not check["passed"]]
    return {"eligible": not failed, "checks": checks, "failedCriteria": failed, "sampleCounts": counts,
            "identityKnownBinaryBrier": None if target is None else float(reference),
            "minimumFinalAssessmentDenominator": 50, "denominatorsBelow50": insufficient,
            "sampleSizeSufficientForFinalAssessment": not insufficient,
            "sampleSizeReason": "quality_denominators_below_50" if insufficient else "quality_denominators_at_least_50",
            "confidenceIntervals": {key: selected.get(key) for key in
                                    ("selectiveAccuracy95CI", "positivePrecision95CI", "unknownRecall95CI")},
            "scope": "Development point estimates only; final independent and real-use evidence still required."}


def select_development_variant(variants, raw_selection_nll):
    """Prefer coverage only among eligible requested-calibration variants."""
    assessments = {}
    for name, variant in variants.items():
        split = variant["splitMetrics"]["model-selection"]
        assessment = development_eligibility(split["calibrated"], split["raw"])
        nll = variant.get("selectionNll")
        finite_nll = nll is not None and bool(np.isfinite(nll))
        assessment["selectedCalibrationNll"] = float(nll) if finite_nll else None
        assessment["calibrationMode"] = variant["calibrationMode"]
        if not finite_nll:
            assessment["eligible"] = False
            assessment["failedCriteria"].append("undefined_selection_nll")
        assessments[name] = assessment
    eligible = [name for name in variants if assessments[name]["eligible"]]
    selected = min(eligible, key=lambda name: (
        -assessments[name]["checks"]["knownCoverage"]["value"],
        assessments[name]["selectedCalibrationNll"], name)) if eligible else None
    diagnostic = [name for name, nll in raw_selection_nll.items()
                  if name in variants and nll is not None and bool(np.isfinite(nll))]
    best_diagnostic = min(diagnostic, key=lambda name: (raw_selection_nll[name], name)) if diagnostic else None
    return {"selectedVariant": selected, "bestDiagnosticVariant": best_diagnostic,
            "diagnosticSelectionCriterion": "Lowest raw model-selection NLL before calibration; diagnostic only, not quality eligibility.",
            "selectionCriterion": "Requested-calibration model-selection quality gates, then maximum known coverage, then minimum selected-calibration NLL; null when none eligible.",
            "selectionAssessment": {"selectionSplit": "model-selection", "calibrationFitSplit": "calibration",
                                    "finalTestUsed": False, "candidates": assessments,
                                    "eligibleVariants": eligible, "reason": "eligible_candidate_selected" if selected else "no_eligible_candidate"}}


def save_model(path, model, config, rows):
    torch.save({"state_dict": model.state_dict(), "inputs": model.mean.numel(), "hidden": config["hidden"],
                "classes": list(CLASSES), "seed": config["seed"],
                "classWeighting": config.get("classWeighting", "balanced"),
                "classWeights": config.get("classWeights"), "trainingClassCounts": config.get("trainingClassCounts"),
                "trainingSampleIds": [r["sampleId"] for r in rows]}, path)


def run(args):
    started = time.monotonic()
    class_weighting = getattr(args, "class_weighting", "balanced")
    if class_weighting not in CLASS_WEIGHTING:
        raise ValueError(f"Unsupported class weighting: {class_weighting}")
    out = args.out
    out.mkdir(parents=True, exist_ok=False)
    x, y, rows = load_data(args.labels, args.inventory, args.cache)
    feature_pipeline = read(args.cache/"index.json").get("featurePipeline", {
        "kind": "legacy-v15-frozen-features", "dimensions": x.shape[1]})
    ids = {split: [i for i, r in enumerate(rows) if r["split"] == split] for split in SPLITS}
    train, valid, cal = (ids[s] for s in SPLITS)
    proof = {"labels": {"path": str(args.labels), "sha256": sha(args.labels)},
             "inventory": {"path": str(args.inventory), "sha256": sha(args.inventory)},
             "featureIndex": {"path": str(args.cache/"index.json"), "sha256": sha(args.cache/"index.json")},
             "sources": {str(p.resolve()): sha(p) for p in
                         (Path(__file__), Path(__file__).with_name("calibration.py"), Path(__file__).with_name("features.py"))},
             "splitSampleIds": {s: [rows[i]["sampleId"] for i in idx] for s, idx in ids.items()},
             "splitComponents": {s: sorted({rows[i]["componentId"] for i in idx}) for s, idx in ids.items()},
             "classCounts": {s: {c: sum(rows[i]["study_visual_support"] == c for i in idx) for c in CLASSES} for s, idx in ids.items()},
             "seed": args.seed, "threads": args.threads, "classWeighting": class_weighting,
             "featurePipeline": feature_pipeline,
             "calibrationMode": args.calibration, "finalTest": False,
             "exposure": "See pinned inventory per-image exposure. B splits are development only; new synthetic additions do not erase legacy A exposure."}
    input_hashes = {str(args.labels): sha(args.labels), str(args.inventory): sha(args.inventory),
                   str(args.cache/"index.json"): sha(args.cache/"index.json"),
                   str(args.cache/"features.npy"): sha(args.cache/"features.npy"),
                   str(args.cache/"a-logits.npy"): sha(args.cache/"a-logits.npy")}
    write(out/"pre-fit.json", proof)
    candidates = []
    for hidden in (0, 64):
        model, result = fit_head(x[train], y[train], x[valid], y[valid], hidden, args.epochs, args.seed,
                                 class_weighting=class_weighting)
        result["seed"] = args.seed
        path = out/f"b-hidden{hidden}.pt"
        save_model(path, model, result, [rows[i] for i in train])
        write(out/f"b-hidden{hidden}-history.json", result)
        candidates.append((result["selectionLoss"], model, result, path))
        print(json.dumps({"candidateHidden": hidden, "epoch": result["selectedEpoch"], "selectionLoss": result["selectionLoss"]}), flush=True)
    _, model, chosen, checkpoint = min(candidates, key=lambda item: item[0])
    with torch.no_grad():
        b_logits = model(x)
    variants = {"b": {"logits": b_logits, "checkpoint": str(checkpoint), "selected": chosen}}
    fusion_state = {"status": "pending", "reason": "OOF fusion not requested"}
    if args.fusion_folds:
        try:
            folds = group_folds(rows, train, args.fusion_folds)
            oof = torch.empty((len(rows), 3))
            fold_proof = []
            for fold, held in enumerate(folds):
                fit = [i for i in train if i not in set(held)]
                fold_model, info = fit_head(x[fit], y[fit], x[valid], y[valid], chosen["hidden"], args.epochs, args.seed+fold+1,
                                           class_weighting=class_weighting)
                with torch.no_grad():
                    oof[held] = fold_model(x[held])
                fold_proof.append({"fold": fold, "fitSampleIds": [rows[i]["sampleId"] for i in fit],
                                   "heldSampleIds": [rows[i]["sampleId"] for i in held], "selectedEpoch": info["selectedEpoch"],
                                   "classWeighting": info["classWeighting"], "classWeights": info["classWeights"],
                                   "trainingClassCounts": info["trainingClassCounts"]})
            # Probabilities are features only. A predictions are not labels.
            a = legacy_encoding(rows)
            fusion_x = torch.cat((torch.softmax(b_logits, 1), a), 1)
            fusion_x[train, :3] = torch.softmax(oof[train], 1)
            fusion, info = fit_head(fusion_x[train], y[train], fusion_x[valid], y[valid], 0, args.epochs, args.seed,
                                   class_weighting=class_weighting)
            info["seed"] = args.seed
            path = out/"fusion.pt"
            save_model(path, fusion, info, [rows[i] for i in train])
            write(out/"fusion-history.json", info)
            with torch.no_grad():
                inference_x = torch.cat((torch.softmax(b_logits, 1), a), 1)
                variants["a+b"] = {"logits": fusion(inference_x), "checkpoint": str(path), "selected": info}
            fusion_state = {"status": "trained", "folds": fold_proof,
                            "scope": "OOF for B; A already exposed to source images. Fresh final test still required."}
        except ValueError as exc:
            fusion_state = {"status": "pending", "reason": str(exc)}
    write(out/"fusion-proof.json", fusion_state)
    # Preserve the former raw-NLL choice as diagnostic only. Eligibility is
    # assessed after calibration fits, using model-selection (never test) metrics.
    raw_selection_nll = {name: float(F.cross_entropy(value["logits"][valid], y[valid]))
                         for name, value in variants.items()}
    report, predictions_rows = {}, []
    for name, value in variants.items():
        temperature, joint = fit_temperature(value["logits"][cal], y[cal])
        raw = probability(value["logits"])
        factorized = fit_factorized(raw[cal], y[cal].numpy(), [rows[i]["componentId"] for i in cal])
        methods = {"identity": (raw, {"method": "identity"}),
                   "joint-temperature": (probability(value["logits"], temperature), {**joint, "method": "joint-temperature"}),
                   "factorized": (apply_factorized(raw, factorized), factorized)}
        comparisons = {}
        for method, (p, fit) in methods.items():
            gate_threshold, gate_info = choose_threshold(p[cal], y[cal].numpy())
            comparisons[method] = {"calibration": fit, "threshold": gate_threshold, "gate": gate_info,
                                   "splitMetrics": {s: metrics(p[idx], y[idx].numpy(), gate_threshold) for s, idx in ids.items()}}
        corrected, calibration = methods[args.calibration]
        threshold = comparisons[args.calibration]["threshold"]
        gate = comparisons[args.calibration]["gate"]
        raw_threshold = comparisons["identity"]["threshold"]
        selected_nll = float(-np.log(np.clip(corrected[valid][np.arange(len(valid)), y[valid].numpy()], 1e-12, 1.)).mean())
        report[name] = {"checkpoint": value["checkpoint"], "checkpointSha256": sha(value["checkpoint"]),
                        "hidden": value["selected"]["hidden"], "calibration": calibration, "threshold": threshold,
                        "classWeighting": class_weighting, "classWeights": value["selected"]["classWeights"],
                        "trainingClassCounts": value["selected"]["trainingClassCounts"],
                        "selectionNll": selected_nll, "rawSelectionNll": raw_selection_nll[name],
                        "calibrationMode": args.calibration, "calibrationComparisons": comparisons,
                        "rawThreshold": raw_threshold, "gate": gate,
                        "splitMetrics": {s: {"raw": metrics(raw[idx], y[idx].numpy(), raw_threshold),
                        "calibrated": metrics(corrected[idx], y[idx].numpy(), threshold)} for s, idx in ids.items()},
                        "subgroups": {s: subgroup_metrics(corrected[idx], y[idx].numpy(), [rows[i] for i in idx], threshold)
                                      for s, idx in ids.items()}}
        pred = predictions(corrected, threshold)
        for i, row in enumerate(rows):
            q = float(corrected[i, 1]/max(corrected[i, :2].sum(), 1e-12)) if pred[i] != 2 else None
            predictions_rows.append({"sampleId": row["sampleId"], "split": row["split"], "componentId": row["componentId"],
                                     "truth": row["study_visual_support"], "variant": name, "rawProbabilities": raw[i].tolist(),
                                     "calibratedProbabilities": corrected[i].tolist(), "prediction": CLASSES[int(pred[i])],
                                     "q": q, "aPredictions": row["aPredictions"], "reason": row["reason"],
                                     "reviewMetadata": {k: row["review"][k] for k in
                                      ("visibility", "head", "gaze", "partialBodyConditions", "applicable", "humanReviewed")
                                      if k in row["review"]}})
    selection = select_development_variant(report, raw_selection_nll)
    for name in report:
        report[name]["developmentEligibility"] = selection["selectionAssessment"]["candidates"][name]
    verify_unchanged(read(args.cache/"before.json")["sources"])
    verify_unchanged(input_hashes)
    write(out/"predictions.json", {"classes": list(CLASSES), "rows": predictions_rows})
    write(out/"result.json", {"completedAtUtc": datetime.now(timezone.utc).isoformat(), **selection,
                              "featurePipeline": feature_pipeline,
                              "classWeighting": class_weighting, "variants": report,
                              "fusion": fusion_state, "existingModelSourcesUnchanged": True, "seconds": time.monotonic()-started,
                              "operationalReady": False, "independentFinalTest": "not performed",
                              "limitations": ["Pixel-reviewed synthetic development subset, not operational evidence.",
                                               "Calibration metrics are in-sample for calibration and cannot establish deployment quality.",
                                               "This study head does not consume auxiliary ground-truth annotations; any auxiliary prediction fusion needs a separate verified experiment."]})
    print(json.dumps({"selectedVariant": selection["selectedVariant"], "bestDiagnosticVariant": selection["bestDiagnosticVariant"],
                      "classWeighting": class_weighting, "rows": len(rows), "existingModelSourcesUnchanged": True,
                      "operationalReady": False, "output": str(out)}), flush=True)


def build_parser():
    parser = argparse.ArgumentParser()
    parser.add_argument("--labels", type=Path, required=True)
    parser.add_argument("--inventory", type=Path, default=BASE/"inventory/manifest.json")
    parser.add_argument("--cache", type=Path, default=BASE/"features/v1")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--epochs", type=int, default=400)
    parser.add_argument("--seed", type=int, default=20261102)
    parser.add_argument("--fusion-folds", type=int, default=0)
    parser.add_argument("--threads", type=int, default=1)
    parser.add_argument("--calibration", choices=("identity", "joint-temperature", "factorized"), default="factorized")
    parser.add_argument("--class-weighting", choices=CLASS_WEIGHTING, default="balanced")
    return parser


if __name__ == "__main__":
    parser = build_parser()
    args = parser.parse_args()
    if args.epochs < 1 or args.fusion_folds == 1 or args.fusion_folds < 0 or args.threads < 1:
        parser.error("epochs/threads must be positive; fusion-folds must be 0 or >=2")
    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    run(args)
