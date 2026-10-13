"""Fit four predeclared spatial-view candidates, then seal before heldout access."""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import sys
import time
from pathlib import Path

sys.dont_write_bytecode = True
import numpy as np
import torch
from torch import nn

from core import (
    AXES, MODEL_IDS, MODEL_NAMES, PREPROCESS, VIEWS, ImageClassifier,
    choose_thresholds, encoder, environment, export_onnx, file_record,
    group_metrics, image_tensor, labels_tensor, make_head, metrics, now, prediction_rows,
    read_manifest, save_json, set_seed, sha256, validation_gate,
)


def masked_loss(logits, targets, mask, positive_weights=None):
    loss = nn.functional.binary_cross_entropy_with_logits(logits, targets, reduction="none", pos_weight=positive_weights)
    return (loss * mask).sum() / mask.sum().clamp_min(1)


def train_head(train_features, train_samples, validation_features, validation_samples, seed, max_epochs, patience):
    if not train_samples or any(s["split"] != "train" for s in train_samples):
        raise ValueError("Head fitting accepts train samples only")
    if not validation_samples or any(s["split"] != "validation" for s in validation_samples):
        raise ValueError("Checkpoint selection accepts validation samples only")
    targets, mask = labels_tensor(train_samples)
    validation_targets, validation_mask = labels_tensor(validation_samples)
    if not mask.sum() or not validation_mask.sum():
        raise ValueError("No known fit/validation labels")
    positives, negatives = (targets * mask).sum(0), ((1 - targets) * mask).sum(0)
    weights = torch.where((positives > 0) & (negatives > 0), (negatives / positives.clamp_min(1)).clamp(0.25, 4), torch.ones_like(positives))
    head = make_head(train_features.shape[1], seed)
    optimizer = torch.optim.AdamW(head.parameters(), lr=0.003, weight_decay=0.01)
    history, best_loss, best_epoch, best_state, stale = [], float("inf"), None, None, 0
    for epoch in range(1, max_epochs + 1):
        head.train()
        optimizer.zero_grad(set_to_none=True)
        loss = masked_loss(head(train_features), targets, mask, weights)
        loss.backward()
        nn.utils.clip_grad_norm_(head.parameters(), 5)
        optimizer.step()
        head.eval()
        with torch.inference_mode():
            validation_loss = float(masked_loss(head(validation_features), validation_targets, validation_mask))
        if not np.isfinite(validation_loss) or not torch.isfinite(loss):
            raise ValueError("Nonfinite loss")
        history.append({"epoch": epoch, "trainingLoss": float(loss.detach()), "validationLoss": validation_loss})
        if validation_loss < best_loss - 1e-6:
            best_loss, best_epoch, best_state, stale = validation_loss, epoch, copy.deepcopy(head.state_dict()), 0
        else:
            stale += 1
        if stale >= patience:
            break
    if best_state is None:
        raise ValueError("No finite checkpoint selected")
    head.load_state_dict(best_state)
    head.eval()
    return head, {"seed": seed, "maxEpochs": max_epochs, "earlyStoppingPatience": patience,
                  "epochsRun": len(history), "bestEpoch": best_epoch, "bestValidationLoss": best_loss,
                  "optimizer": "AdamW", "learningRate": 0.003, "weightDecay": 0.01,
                  "positiveWeightsTrainOnly": weights.tolist(), "history": history,
                  "headParameterCount": sum(p.numel() for p in head.parameters()),
                  "encoderFrozen": True, "unknownGroundTruthMasked": True}


def extract_features(backbone, samples, view_count, variants):
    if len(variants) > 1 and any(s["split"] != "train" for s in samples):
        raise ValueError("Augmentation requires train samples only")
    features, expanded, timings = [], [], []
    with torch.inference_mode():
        for augmentation in variants:
            for sample in samples:
                start = time.perf_counter()
                images = image_tensor(sample["path"], view_count, augmentation)
                preprocessed = time.perf_counter()
                feature = backbone(images).reshape(1, -1).clone()
                features.append(feature)
                expanded.append(sample)
                timings.append({"sampleId": sample["sampleId"], "augmentation": augmentation,
                                "inputSha256": hashlib.sha256(images.numpy().tobytes()).hexdigest(),
                                "preprocessMs": (preprocessed - start) * 1000,
                                "encoderMs": (time.perf_counter() - preprocessed) * 1000})
    return torch.cat(features), expanded, timings


def verify_sources(records):
    for record in records:
        if file_record(record["path"]) != record:
            raise ValueError(f"Training source changed: {record['path']}")


def select_candidates(candidates, entries):
    """Predeclared validation gates and 2-view cost justification, no test inputs."""
    by_id = {candidate["modelId"]: candidate for candidate in candidates}
    entry_by_id = {entry["modelId"]: entry for entry in entries}
    decisions = {}
    for candidate in candidates:
        model_id = candidate["modelId"]
        entry = entry_by_id[model_id]
        justification = {"required": entry["metadata"]["viewCount"] == 2, "passed": True}
        if justification["required"]:
            baseline = by_id[model_id.replace("-2view", "-1view")]
            current_ba, baseline_ba = candidate["validationGate"]["threeBehaviorMeanBalancedAccuracy"], baseline["validationGate"]["threeBehaviorMeanBalancedAccuracy"]
            improvement = current_ba - baseline_ba if current_ba is not None and baseline_ba is not None else None
            axis_deltas = {axis: candidate["validationMetrics"][axis]["balancedAccuracy"] - baseline["validationMetrics"][axis]["balancedAccuracy"]
                           if candidate["validationMetrics"][axis]["balancedAccuracy"] is not None and baseline["validationMetrics"][axis]["balancedAccuracy"] is not None else None
                           for axis in ["phone_interaction", "reading_or_writing"]}
            justification = {"required": True, "baselineModelId": baseline["modelId"], "behaviorMeanBalancedAccuracyDelta": improvement,
                             "axisBalancedAccuracyDeltas": axis_deltas,
                             "passed": improvement is not None and improvement >= 0.04 - 1e-12 and all(delta is not None and delta >= -0.05 - 1e-12 for delta in axis_deltas.values())}
        decisions[model_id] = {"validationGate": candidate["validationGate"], "twoViewCostJustification": justification,
                               "eligible": candidate["validationGate"]["passed"] and justification["passed"]}
    ranked = sorted(candidates, key=lambda candidate: (candidate["training"]["bestValidationLoss"], candidate["modelId"]))
    eligible = [candidate for candidate in ranked if decisions[candidate["modelId"]]["eligible"]]
    primary_id = eligible[0]["modelId"] if eligible else None
    alternative_id = None
    if primary_id is not None:
        cheaper = [candidate for candidate in ranked if candidate["modelId"] != primary_id
                   and entry_by_id[candidate["modelId"]]["metadata"]["viewCount"] == 1
                   and candidate["validationGate"]["passed"]
                   and entry_by_id[candidate["modelId"]]["onnx"]["bytes"] < entry_by_id[primary_id]["onnx"]["bytes"]]
        if cheaper:
            alternative_id = min(cheaper, key=lambda candidate: (entry_by_id[candidate["modelId"]]["onnx"]["bytes"], candidate["training"]["bestValidationLoss"], candidate["modelId"]))["modelId"]
    return {"selectedModelId": primary_id, "resourceAlternativeModelId": alternative_id,
            "rankedModelIds": [candidate["modelId"] for candidate in ranked], "eligibility": decisions,
            "additionalFineTuningNeeded": not bool(eligible)}


def fit(args):
    start, started_at = time.perf_counter(), now()
    if (args.output / "final-selection.json").exists() or (args.output / "selection-seal.json").exists():
        raise ValueError("Existing selection is immutable; use a new output experiment")
    set_seed(args.seed)
    source_records = [file_record(path) for path in sorted(Path(__file__).resolve().parent.iterdir()) if path.is_file() and path.suffix in {".py", ".md"}]
    protocol_record = file_record(args.protocol)
    if args.expected_protocol_sha and protocol_record["sha256"] != args.expected_protocol_sha:
        raise ValueError("Protocol SHA differs")
    parity_record = file_record(args.parity_criteria)
    parity_criteria = json.loads(args.parity_criteria.read_text())
    if parity_criteria.get("protocolSha256") != protocol_record["sha256"] or parity_criteria.get("precision") != "fp32" or not parity_criteria.get("frozenBeforeEvaluation"):
        raise ValueError("Parity criteria do not match the frozen protocol")
    _, samples, evidence = read_manifest(args.manifest, {"train", "validation"}, {"train", "validation"})
    if args.expected_manifest_sha and evidence["manifest"]["sha256"] != args.expected_manifest_sha:
        raise ValueError("Train/validation manifest SHA differs")
    train_samples, validation_samples = ([s for s in samples if s["split"] == split] for split in ["train", "validation"])
    args.output.mkdir(parents=True, exist_ok=True)
    save_json(args.output / "dataset-evidence.json", evidence)
    save_json(args.output / "fit-start.json", {
        "startedAt": started_at, "sourceRecords": source_records, "protocol": protocol_record, "parityCriteria": parity_record,
        "dataset": evidence["manifest"], "heldoutAccess": "No heldout manifest accepted by fit",
        "candidates": [f"{MODEL_IDS[name]}-v2-{views}view" for name in MODEL_NAMES for views in [1, 2]],
        "config": {"seed": args.seed, "maxEpochs": args.max_epochs, "patience": args.patience,
                   "head": "MLP128", "augmentationVariants": [0, 1, 2, 3]},
    }, exclusive=True)
    entries, candidates = [], []
    for model_name in MODEL_NAMES:
        backbone, feature_count, provenance = encoder(model_name)
        for view_count in [1, 2]:
            candidate_start = time.perf_counter()
            model_id = f"{MODEL_IDS[model_name]}-v2-{view_count}view"
            train_features, augmented_train_samples, train_timings = extract_features(backbone, train_samples, view_count, (0, 1, 2, 3))
            validation_features, _, validation_timings = extract_features(backbone, validation_samples, view_count, (0,))
            feature_mean, feature_scale = train_features.mean(0), train_features.std(0, correction=0).clamp_min(0.05)
            normalized_train, normalized_validation = (train_features - feature_mean) / feature_scale, (validation_features - feature_mean) / feature_scale
            features_path = args.output / "features" / f"{model_id}.npz"
            features_path.parent.mkdir(parents=True, exist_ok=True)
            np.savez_compressed(features_path, train=train_features.numpy(), validation=validation_features.numpy(),
                                feature_mean=feature_mean.numpy(), feature_scale=feature_scale.numpy(),
                                train_sample_ids=np.array([s["sampleId"] for s in augmented_train_samples]),
                                validation_sample_ids=np.array([s["sampleId"] for s in validation_samples]))
            head, training = train_head(normalized_train, augmented_train_samples, normalized_validation, validation_samples, args.seed, args.max_epochs, args.patience)
            with torch.inference_mode():
                validation_logits = head(normalized_validation).numpy()
                train_logits = head(normalized_train[:len(train_samples)]).numpy()
            thresholds, threshold_details = choose_thresholds(validation_logits, validation_samples)
            model = ImageClassifier(backbone, head, feature_mean, feature_scale, view_count).eval()
            checkpoint_path = args.output / "checkpoints" / f"{model_id}.pt"
            checkpoint_path.parent.mkdir(parents=True, exist_ok=True)
            torch.save({"modelId": model_id, "architecture": model_name, "viewCount": view_count,
                        "featureCount": feature_count, "state_dict": model.state_dict(),
                        "thresholds": thresholds, "axes": AXES, "encoderProvenance": provenance}, checkpoint_path)
            reference = image_tensor(validation_samples[0]["path"], view_count)
            exported = export_onnx(model, args.output / "export" / f"{model_id}.onnx", reference)
            reference_path = args.output / "reference" / f"{model_id}-validation.npz"
            reference_path.parent.mkdir(parents=True, exist_ok=True)
            np.savez_compressed(reference_path, logits=validation_logits,
                                sample_ids=np.array([s["sampleId"] for s in validation_samples]),
                                profile_input=reference.numpy())
            preprocessing = {**PREPROCESS, "views": VIEWS[:view_count], "orientation": "EXIF transpose before crop", "augmentationOrder": "train-only augmentation before both views"}
            entry = {
                "modelId": model_id, "inputKind": "image", "onnx": {key: exported[key] for key in ["path", "bytes", "sha256"]},
                "inputName": "images", "outputName": "logits", "inputShape": [view_count, 3, 224, 224],
                "outputShape": [1, 4], "axes": AXES, "preprocess": preprocessing, "thresholds": thresholds,
                "abstention": None, "calibration": {"split": "validation", "method": "axis-wise balanced-accuracy threshold grid", "details": threshold_details,
                                                     "note": "Sigmoid scores are not calibrated probabilities. No abstention is implemented."},
                "metadata": {"architecture": model_name, "viewCount": view_count, "headKind": "mlp128", "encoderProvenance": provenance,
                             "totalParameterCount": sum(p.numel() for p in model.parameters()), "headParameterCount": training["headParameterCount"],
                             "protocol": protocol_record, "parityCriteria": parity_record,
                             "fittingSplit": "train", "featureNormalizationFitSplit": "train original and train augmentation", "selectionSplit": "validation"},
            }
            candidate = {
                "modelId": model_id, "training": training, "thresholds": thresholds,
                "trainMetricsOriginalOnly": metrics(train_logits, train_samples, thresholds),
                "validationMetrics": metrics(validation_logits, validation_samples, thresholds),
                "validationGroupMetrics": group_metrics(validation_logits, validation_samples, thresholds),
                "checkpoint": file_record(checkpoint_path), "onnx": exported, "features": file_record(features_path),
                "validationReference": file_record(reference_path), "trainTimings": train_timings,
                "validationTimings": validation_timings, "elapsedSeconds": time.perf_counter() - candidate_start,
            }
            candidate["validationGate"] = validation_gate(candidate["validationMetrics"])
            entries.append(entry)
            candidates.append(candidate)
            save_json(args.output / "candidates" / f"{model_id}.json", candidate)
            save_json(args.output / "validation" / f"{model_id}.json", {"modelId": model_id, "rows": prediction_rows(validation_logits, validation_samples, model_id, thresholds)})
            save_json(args.output / "fit-progress.json", {"status": "FITTING", "completed": [c["modelId"] for c in candidates], "heldoutInferencePerformed": False})
            print(f"FITTED {model_id}: validation loss={training['bestValidationLoss']:.6f}, epoch={training['bestEpoch']}, bytes={exported['bytes']}", flush=True)
    _, _, final_evidence = read_manifest(args.manifest, {"train", "validation"}, {"train", "validation"})
    if final_evidence != evidence:
        raise ValueError("Train/validation dataset changed during fitting")
    verify_sources(source_records)
    if file_record(args.protocol) != protocol_record:
        raise ValueError("Protocol changed during fitting")
    if file_record(args.parity_criteria) != parity_record:
        raise ValueError("Parity criteria changed during fitting")
    decision = select_candidates(candidates, entries)
    winner_id = decision["selectedModelId"]
    for entry in entries:
        entry["metadata"]["selectedByValidationGateThenLoss"] = entry["modelId"] == winner_id
        entry["metadata"]["resourceAlternative"] = entry["modelId"] == decision["resourceAlternativeModelId"]
    save_json(args.output / "models.json", {"schemaVersion": 1, "models": entries})
    save_json(args.output / "export" / "manifest.json", {"schemaVersion": 1, "models": entries})
    final_selection = {
        "schemaVersion": 1, "frozenAt": now(), "startedAt": started_at,
        "status": "FROZEN_BEFORE_HELDOUT_INFERENCE", "protocol": protocol_record,
        "parityCriteria": parity_record, "parityPolicy": parity_criteria,
        "sourceRecords": source_records, "dataset": evidence,
        "selectionSplit": "validation", "selectionCriterion": "predeclared validation gate and 2-view cost justification, then lowest masked unweighted validation BCE, modelId ascending on exact tie",
        "phase": "frozen-backbone-candidates", **decision,
        "selected": [entry for entry in entries if entry["modelId"] in {winner_id, decision["resourceAlternativeModelId"]}],
        "allModels": entries, "allCheckpoints": [candidate["checkpoint"] for candidate in candidates],
        "candidateRecords": [file_record(args.output / "candidates" / f"{candidate['modelId']}.json") for candidate in candidates],
        "modelManifest": file_record(args.output / "export" / "manifest.json"),
        "heldoutInferencePerformed": False,
        "futureTuning": "Requires a new experiment version and untouched heldout evidence; evaluation input is accepted only by evaluate.py after this seal.",
    }
    save_json(args.output / "final-selection.json", final_selection, exclusive=True)
    save_json(args.output / "selection-seal.json", {"sealedAt": now(), "selection": file_record(args.output / "final-selection.json"),
                                                   "heldoutInferencePerformed": False, "writePolicy": "exclusive creation, flush + fsync"}, exclusive=True)
    save_json(args.output / "fit-result.json", {"status": "PASS_FIT_EXPORT_AND_PRE_HELDOUT_SEAL", "finishedAt": now(), "startedAt": started_at,
                                               "selectedModelId": winner_id, "selectionSeal": file_record(args.output / "selection-seal.json"),
                                               "candidates": candidates, "environment": environment(), "elapsedSeconds": time.perf_counter() - start,
                                               "heldoutInferencePerformed": False})
    print(f"PASS_FIT_EXPORT_AND_PRE_HELDOUT_SEAL selected={winner_id} seal={sha256(args.output / 'selection-seal.json')}", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--parity-criteria", type=Path, default=Path(".local/vision-classifiers-v2/planning/parity-criteria.json"))
    parser.add_argument("--output", type=Path, default=Path(".local/vision-classifiers-v2/training/run1"))
    parser.add_argument("--expected-manifest-sha")
    parser.add_argument("--expected-protocol-sha")
    parser.add_argument("--seed", type=int, default=20261012)
    parser.add_argument("--max-epochs", type=int, default=300)
    parser.add_argument("--patience", type=int, default=40)
    args = parser.parse_args()
    if args.max_epochs < 1 or args.patience < 1:
        parser.error("Epoch and patience must be positive")
    fit(args)


if __name__ == "__main__":
    main()
