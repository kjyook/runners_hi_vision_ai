"""Frozen pretrained image encoders, train-only heads, validation-only selection."""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import time
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
import onnxruntime as ort
import torch
from torch import nn

from core import (
    AXES, MODEL_NAMES, PREPROCESS, ImageClassifier, choose_thresholds, encoder,
    environment, export_onnx, extract_features, file_record, image_tensor,
    labels_tensor, make_head, metrics, prediction_rows, read_manifest,
    save_json, set_seed,
)


def masked_loss(logits, targets, mask, positive_weights=None):
    loss = nn.functional.binary_cross_entropy_with_logits(logits, targets, reduction="none", pos_weight=positive_weights)
    return (loss * mask).sum() / mask.sum().clamp_min(1)


def train_head(train_features, train_samples, validation_features, validation_samples, head_kind, seed, max_epochs, patience):
    if any(sample["split"] != "train" for sample in train_samples):
        raise ValueError("Head fitting accepts train samples only")
    if any(sample["split"] != "validation" for sample in validation_samples):
        raise ValueError("Head selection accepts validation samples only")
    targets, mask = labels_tensor(train_samples)
    validation_targets, validation_mask = labels_tensor(validation_samples)
    positives = (targets * mask).sum(0)
    negatives = ((1 - targets) * mask).sum(0)
    weights = torch.where((positives > 0) & (negatives > 0), (negatives / positives.clamp_min(1)).clamp(0.25, 4), torch.ones_like(positives))
    head = make_head(train_features.shape[1], head_kind, seed)
    baseline_state = copy.deepcopy(head.state_dict())
    learning_rate = 0.01 if head_kind == "linear" else 0.003
    optimizer = torch.optim.AdamW(head.parameters(), lr=learning_rate, weight_decay=0.01)
    history, best_loss, best_epoch, best_state, stale = [], float("inf"), None, None, 0
    start = time.perf_counter()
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
        history.append({"epoch": epoch, "trainingLoss": float(loss.detach()), "validationLoss": validation_loss})
        if validation_loss < best_loss - 1e-6:
            best_loss, best_epoch = validation_loss, epoch
            best_state, stale = copy.deepcopy(head.state_dict()), 0
        else:
            stale += 1
        if stale >= patience:
            break
    if best_state is None:
        raise ValueError("No finite validation checkpoint")
    head.load_state_dict(best_state)
    head.eval()
    baseline = make_head(train_features.shape[1], head_kind, seed)
    baseline.load_state_dict(baseline_state)
    baseline.eval()
    return head, baseline, {
        "seed": seed,
        "maxEpochs": max_epochs,
        "epochsRun": len(history),
        "bestEpoch": best_epoch,
        "bestValidationLoss": best_loss,
        "earlyStoppingPatience": patience,
        "learningRate": learning_rate,
        "optimizer": "AdamW",
        "weightDecay": 0.01,
        "positiveWeightsTrainOnly": weights.tolist(),
        "trainKnownLabels": mask.sum(0).tolist(),
        "validationKnownLabels": validation_mask.sum(0).tolist(),
        "history": history,
        "headTrainingSeconds": time.perf_counter() - start,
        "headParameterCount": sum(p.numel() for p in head.parameters()),
        "encoderFrozen": True,
        "unknownGroundTruthMasked": True,
    }


def native_reference(model, samples):
    inputs, logits, rows = [], [], []
    model.eval()
    with torch.inference_mode():
        for sample in samples:
            start = time.perf_counter()
            image = image_tensor(Path(sample["path"])).unsqueeze(0)
            preprocessing_ms = (time.perf_counter() - start) * 1000
            start = time.perf_counter()
            output = model(image).numpy()
            inference_ms = (time.perf_counter() - start) * 1000
            inputs.append(image.numpy())
            logits.append(output)
            rows.append({"sampleId": sample["sampleId"], "preprocessMs": preprocessing_ms, "inferenceMs": inference_ms, "inputSha256": hashlib.sha256(image.numpy().tobytes()).hexdigest()})
    return np.concatenate(inputs), np.concatenate(logits), rows


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", type=Path, default=Path(".local/vision-classifiers-v1/dataset/manifest.json"))
    parser.add_argument("--output", type=Path, default=Path(".local/vision-classifiers-v1/training"))
    parser.add_argument("--models", nargs="+", choices=MODEL_NAMES, default=MODEL_NAMES)
    parser.add_argument("--max-epochs", type=int, default=300)
    parser.add_argument("--patience", type=int, default=40)
    parser.add_argument("--seed", type=int, default=20261012)
    parser.add_argument("--expected-manifest-sha")
    args = parser.parse_args()
    start = time.perf_counter()
    set_seed(args.seed)
    manifest, samples, dataset_evidence = read_manifest(args.manifest)
    if args.expected_manifest_sha and dataset_evidence["manifest"]["sha256"] != args.expected_manifest_sha:
        raise ValueError("Dataset manifest differs from parent-sealed SHA")
    args.output.mkdir(parents=True, exist_ok=True)
    save_json(args.output / "dataset-evidence.json", dataset_evidence)
    splits = {name: [sample for sample in samples if sample["split"] == name] for name in sorted({sample["split"] for sample in samples})}
    if not bool(labels_tensor(splits["train"])[1].sum()) or not bool(labels_tensor(splits["validation"])[1].sum()):
        raise ValueError("No known train/validation labels")
    exports, results, all_prediction_rows = [], [], []
    for model_name in args.models:
        model_start = time.perf_counter()
        backbone, feature_count, provenance = encoder(model_name, args.output / "cache")
        feature_map, extraction_timings = {}, {}
        for split_name, split_samples in splits.items():
            values, _, timings = extract_features(backbone, split_samples)
            feature_map[split_name] = values
            extraction_timings[split_name] = timings
        augmented_features, augmented_samples, augmentation_timings = extract_features(backbone, splits["train"], variants=(1, 2, 3))
        train_features = torch.cat([feature_map["train"], augmented_features])
        train_samples = splits["train"] + augmented_samples
        feature_mean = train_features.mean(0)
        feature_scale = train_features.std(0, correction=0).clamp_min(0.05)
        normalized = {split: (values - feature_mean) / feature_scale for split, values in feature_map.items()}
        normalized_train = (train_features - feature_mean) / feature_scale
        model_features_path = args.output / "features" / f"{model_name}.npz"
        model_features_path.parent.mkdir(parents=True, exist_ok=True)
        np.savez_compressed(model_features_path, feature_mean=feature_mean.numpy(), feature_scale=feature_scale.numpy(), **{split: values.numpy() for split, values in feature_map.items()})
        candidates = []
        for head_kind in ["linear", "mlp"]:
            model_id = f"{model_name}-{head_kind}"
            head, baseline, training = train_head(normalized_train, train_samples, normalized["validation"], splits["validation"], head_kind, args.seed, args.max_epochs, args.patience)
            with torch.inference_mode():
                validation_logits = head(normalized["validation"]).numpy()
            thresholds, calibration_details = choose_thresholds(validation_logits, splits["validation"])
            baseline_metrics, trained_metrics = {}, {}
            for split_name, split_samples in splits.items():
                with torch.inference_mode():
                    baseline_logits = baseline(normalized[split_name]).numpy()
                    trained_logits = head(normalized[split_name]).numpy()
                baseline_thresholds = dict.fromkeys(AXES, 0.5)
                baseline_metrics[split_name] = metrics(baseline_logits, split_samples, baseline_thresholds)
                trained_metrics[split_name] = metrics(trained_logits, split_samples, thresholds)
                all_prediction_rows.extend(prediction_rows(baseline_logits, split_samples, model_id, "before-head-training", baseline_thresholds))
                all_prediction_rows.extend(prediction_rows(trained_logits, split_samples, model_id, "after-head-training", thresholds))
            model = ImageClassifier(backbone, head, feature_mean, feature_scale).eval()
            checkpoint_path = args.output / "checkpoints" / f"{model_id}.pt"
            checkpoint_path.parent.mkdir(parents=True, exist_ok=True)
            torch.save({"modelId": model_id, "encoderProvenance": provenance, "headKind": head_kind, "state_dict": model.state_dict(), "thresholds": thresholds, "preprocess": PREPROCESS, "axes": AXES, "seed": args.seed}, checkpoint_path)
            reference_sample = splits["validation"][0]
            reference_tensor = image_tensor(Path(reference_sample["path"])).unsqueeze(0)
            profile_input_path = args.output / "reference" / "validation-profile-input.npy"
            profile_input_path.parent.mkdir(parents=True, exist_ok=True)
            np.save(profile_input_path, reference_tensor.numpy())
            exported = export_onnx(model, args.output / "export" / f"{model_id}.onnx", reference_tensor)
            reference_inputs, reference_logits, reference_timings = native_reference(model, samples)
            reference_path = args.output / "reference" / f"{model_id}.npz"
            reference_path.parent.mkdir(parents=True, exist_ok=True)
            np.savez_compressed(reference_path, inputs=reference_inputs, logits=reference_logits, sample_ids=np.array([sample["sampleId"] for sample in samples]))
            options = ort.SessionOptions()
            options.intra_op_num_threads = 4
            options.inter_op_num_threads = 1
            session = ort.InferenceSession(exported["path"], sess_options=options, providers=["CPUExecutionProvider"])
            onnx_rows, onnx_logits = [], []
            for index, sample in enumerate(samples):
                inference_start = time.perf_counter()
                output = session.run(["logits"], {"images": reference_inputs[index:index + 1]})[0]
                onnx_rows.append({"sampleId": sample["sampleId"], "inferenceMs": (time.perf_counter() - inference_start) * 1000})
                onnx_logits.append(output)
            onnx_logits = np.concatenate(onnx_logits)
            maximum_error = float(np.max(np.abs(reference_logits - onnx_logits)))
            if not np.allclose(reference_logits, onnx_logits, atol=2e-4, rtol=2e-4):
                raise ValueError(f"All-image ONNX parity failed: {model_id}: {maximum_error}")
            python_predictions = prediction_rows(reference_logits, samples, model_id, "python-reference", thresholds)
            for row, timing in zip(python_predictions, reference_timings):
                row["inputSha256"] = timing["inputSha256"]
            save_json(args.output / "reference" / f"{model_id}.json", {"modelId": model_id, "sampleIds": [sample["sampleId"] for sample in samples], "rows": python_predictions, "pytorchTimingRows": reference_timings, "onnxTimingRows": onnx_rows, "maxAbsLogitErrorAllImages": maximum_error})
            entry = {
                "modelId": model_id,
                "inputKind": "image",
                "onnx": {key: exported[key] for key in ["path", "bytes", "sha256"]},
                "inputName": "images",
                "outputName": "logits",
                "inputShape": [1, 3, 224, 224],
                "axes": AXES,
                "preprocess": PREPROCESS,
                "thresholds": thresholds,
                "abstention": None,
                "calibration": {"split": "validation", "method": "axis-wise balanced-accuracy threshold grid", "details": calibration_details, "note": "Sigmoid scores are not calibrated probabilities. No abstention is implemented."},
                "metadata": {"architecture": model_name, "headKind": head_kind, "encoderProvenance": provenance, "totalParameterCount": sum(p.numel() for p in model.parameters()), "headParameterCount": training["headParameterCount"], "labelSource": "Agent-generated training/validation labels; external-human not used for tuning", "baseline": "same pretrained encoder and same initialized custom head, before head training"},
            }
            exports.append(entry)
            candidate = {"modelId": model_id, "training": training, "thresholds": thresholds, "baselineMetrics": baseline_metrics, "trainedMetrics": trained_metrics, "onnx": exported, "checkpoint": file_record(checkpoint_path), "reference": file_record(reference_path), "pythonOnnxMaxAbsLogitErrorAllImages": maximum_error, "pythonTimingRows": reference_timings, "onnxTimingRows": onnx_rows, "totalParameterCount": sum(p.numel() for p in model.parameters())}
            candidates.append(candidate)
            save_json(args.output / "candidates" / f"{model_id}.json", candidate)
            print(f"TRAINED {model_id}: best epoch={training['bestEpoch']} val loss={training['bestValidationLoss']:.5f}, ONNX={exported['bytes']} bytes", flush=True)
        # This ranking is fixed by validation loss only; test/external metrics
        # never select the architecture/head/checkpoint/threshold.
        selected = min(candidates, key=lambda value: value["training"]["bestValidationLoss"])["modelId"]
        for entry in exports:
            if entry["metadata"]["architecture"] == model_name:
                entry["metadata"]["selectedForBackboneByValidationLoss"] = entry["modelId"] == selected
        results.append({"architecture": model_name, "provenance": provenance, "featureExtractionTimings": extraction_timings, "trainingAugmentationTimings": augmentation_timings, "featureArtifact": file_record(model_features_path), "featureNormalizationFitSplit": "train only (base + train-only augmentation)", "augmentation": {"variants": ["original", "horizontal mirror", "brightness 0.9", "horizontal mirror + brightness 1.1"], "split": "train only"}, "candidates": candidates, "selectedForBackboneByValidationLoss": selected, "elapsedSeconds": time.perf_counter() - model_start})
        save_json(args.output / "models.json", {"schemaVersion": 1, "models": exports})
        save_json(args.output / "export" / "manifest.json", {"schemaVersion": 1, "models": [entry for entry in exports if entry["metadata"].get("selectedForBackboneByValidationLoss")]})
        save_json(args.output / "training-result.json", {"status": "PARTIAL", "dataset": dataset_evidence, "models": results, "environment": environment(), "seed": args.seed, "elapsedSeconds": time.perf_counter() - start})
        save_json(args.output / "predictions.json", {"schemaVersion": 1, "rows": all_prediction_rows})
    script_dir = Path(__file__).resolve().parent
    source_records = [file_record(path) for path in sorted(script_dir.glob("*.py"))]
    _, _, final_dataset_evidence = read_manifest(args.manifest)
    if final_dataset_evidence != dataset_evidence:
        raise ValueError("Dataset changed during training/export")
    finished_at = datetime.now(timezone.utc).isoformat()
    save_json(args.output / "final-selection.json", {"frozenAt": finished_at, "datasetManifest": dataset_evidence["manifest"], "sourceRecords": source_records, "selectionSplit": "validation", "selectionCriterion": "lowest best checkpoint validation loss for each backbone", "selected": [entry for entry in exports if entry["metadata"].get("selectedForBackboneByValidationLoss")], "allCheckpoints": [candidate["checkpoint"] for result in results for candidate in result["candidates"]], "futureTuning": "Requires a new experiment version; evaluation/external labels were not used for fitting or calibration"})
    save_json(args.output / "training-result.json", {
        "status": "PASS_NATIVE_TRAINING_AND_EXPORT",
        "dataset": dataset_evidence,
        "models": results,
        "environment": environment(),
        "seed": args.seed,
        "elapsedSeconds": time.perf_counter() - start,
        "sourceRecords": source_records,
        "finishedAt": finished_at,
        "datasetUnchangedAtFinish": True,
        "selectionPolicy": "Train-only fitting and augmentation; validation-only early stop, thresholds and head selection; evaluation and both external splits untouched by tuning.",
        "limitations": ["Synthetic training labels and small scene-group counts", "No genuine student-camera training photos", "No behavior-specific calibration/abstention", "No tablet or browser inference performed by this script", "Peak RSS is entire native training/export process, not browser inference memory", "Before-training custom heads are random baselines, not pretrained behavior classifiers", "Test and external-human metrics must be reported separately"],
    })
    print("PASS_NATIVE_TRAINING_AND_EXPORT", flush=True)


if __name__ == "__main__":
    main()
