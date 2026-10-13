"""Train-only YOLO numeric heads; validation-only selection; no YOLO fine-tuning."""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import math
import platform
import resource
import sys
import time
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import torch
from torch import nn

AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
SPLITS = ["train", "validation", "evaluation", "external-human", "external-synthetic"]
FEATURE_VERSION = "yolo26-det-pose-features-78-v1"
FEATURE_DIM = 78
FEATURE_SCHEMA_SHA = "b4086458d7756ea512691775717a780584d3c794a000438effd73eaad27ce81c"
YOLO_ASSETS = {"2e947b787d9e787b93a16772a5f55b1d4d8c4d86f53146149c5d6a642442d6f7": 9941957,
    "93fc5e1d6b7690f33b4e1d60d6e9aec1cea14bdbc361bfae11778969be662078": 12125856}


def save_json(path: Path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n")


def file_record(path: Path):
    value = path.read_bytes()
    return {"path": str(path.resolve()), "bytes": len(value), "sha256": hashlib.sha256(value).hexdigest()}


def labels(samples):
    targets = np.array([[int(sample["labels"][axis] == "yes") for axis in AXES] for sample in samples], dtype=np.float32)
    mask = np.array([[int(sample["labels"][axis] != "unknown") for axis in AXES] for sample in samples], dtype=np.float32)
    return torch.from_numpy(targets), torch.from_numpy(mask)


def read_features(path: Path, schema_path: Path, source_change_proof: Path | None = None):
    batch, schema_record = json.loads(path.read_text()), json.loads(schema_path.read_text())
    schema = schema_record["schema"]
    if schema["version"] != FEATURE_VERSION or schema["length"] != FEATURE_DIM:
        raise ValueError("Unexpected frozen feature schema")
    canonical_schema = json.dumps(schema, ensure_ascii=False, separators=(",", ":")).encode()
    if hashlib.sha256(canonical_schema).hexdigest() != schema_record["sha256"] or schema_record["sha256"] != FEATURE_SCHEMA_SHA:
        raise ValueError("Feature schema integrity differs from fixed research version")
    if batch.get("mode") != "feature-extraction" or batch.get("phase") != "feature-extraction":
        raise ValueError("Expected actual numeric feature-extraction batch, not behavior predictions")
    source_preflight = None
    if batch.get("sourceUnchanged") is not True:
        if source_change_proof is None or batch.get("status") != "source_changed_during_run":
            raise ValueError("Require completed, unchanged-source actual WASM feature batch")
        proof = json.loads(source_change_proof.read_text())
        if proof.get("status") != "EXACT_AGGREGATE_MATCH" or proof.get("expectedAggregate") != proof.get("actualAggregate") \
            or proof.get("actualAggregate") != batch.get("source", {}).get("aggregateSha256") \
            or proof.get("currentAggregate") != batch.get("sourceAtEnd", {}).get("aggregateSha256"):
            raise ValueError("Source-change exception requires exact reconstructed start/end source evidence")
        expected_paths = {"experiments/web-vision-classifiers/adapter.mjs", "experiments/web-vision-classifiers/features.mjs",
            "experiments/web-vision-classifiers/serve.mjs", "experiments/web-vision-classifiers/ui.mjs",
            "experiments/web-vision-classifiers/worker.mjs", "experiments/web-vision-candidates/yolo.mjs"}
        before = {item["path"]: item["sha256"] for item in batch["source"]["files"]}
        after = {item["path"]: item["sha256"] for item in batch["sourceAtEnd"]["files"]}
        supplied = {item["path"]: item for item in proof.get("unchangedFeaturePathHashes", [])}
        if set(supplied) != expected_paths or any(not item["unchanged"] or item["beforeSha256"] != item["afterSha256"]
            or before.get(name) != item["beforeSha256"] or after.get(name) != item["afterSha256"] for name, item in supplied.items()):
            raise ValueError("Feature pipeline must be byte-identical across preflight source change")
        # common.mjs is imported by adapter too; permit only its image-model
        # validation branch to differ, not hashing/errors or feature behavior.
        common_name = "experiments/web-vision-classifiers/common.mjs"
        old_common = source_change_proof.parent / common_name
        end_snapshot = source_change_proof.parent.parent / proof["currentAggregate"] / common_name
        new_common = end_snapshot if end_snapshot.is_file() else Path(__file__).resolve().parents[1] / "common.mjs"
        if file_record(old_common)["sha256"] != before.get(common_name) or file_record(new_common)["sha256"] != after.get(common_name):
            raise ValueError("Common helper source must match captured start/end hashes")
        def outside_image_validation(text):
            start = text.index("  if (model.inputKind === 'image') {")
            end = text.index("\n  requireCondition(model.calibration", start)
            return text[:start] + text[end:]
        if outside_image_validation(old_common.read_text()) != outside_image_validation(new_common.read_text()):
            raise ValueError("Only unused image-model validation may differ for feature preflight")
        source_preflight = {"proof": file_record(source_change_proof), "rawBatchPreserved": True,
            "use": "training-input preflight only", "performanceMainEvidenceEligible": False,
            "commonHelpersOutsideImageValidationUnchanged": True,
            "note": "Only image-normalization validator/tests/docs changed; feature-path bytes identical. Final combined-head browser evaluation required."}
    if batch.get("provider") != "wasm" or batch.get("status") not in {"completed", "source_changed_during_run"}:
        raise ValueError("Require actual completed WASM feature batch")
    if batch.get("source", {}).get("featureSchemaSha256") != schema_record["sha256"]:
        raise ValueError("Feature schema SHA does not match browser source")
    runtime, assets = batch.get("preparation", {}).get("runtime", {}), batch.get("preparation", {}).get("assets", [])
    if runtime.get("executionProviders") != ["wasm"] or runtime.get("wasmThreads") != 1:
        raise ValueError("Expected actual WASM single-thread YOLO extraction")
    if len(assets) != 2 or {asset.get("sha256"): asset.get("bytes") for asset in assets} != YOLO_ASSETS or not all(asset.get("verified") for asset in assets):
        raise ValueError("Pinned pretrained YOLO assets must have verified bytes/SHA")
    records = batch["records"]
    if not records:
        raise ValueError("No feature records")
    expected = {sample["sampleId"]: sample for sample in batch["dataset"]["samples"]}
    seen, groups, hashes = set(), {}, {}
    for row in records:
        sample_id, split = row["sampleId"], row["split"]
        if sample_id in seen:
            raise ValueError("Feature training accepts one actual row per unique photo")
        seen.add(sample_id)
        if row.get("runStatus") != "ok" or row.get("featureVersion") != FEATURE_VERSION or row.get("phase") != "feature-extraction":
            raise ValueError("Failed/unexpected feature row")
        values = np.asarray(row["features"], dtype=np.float32)
        if values.shape != (FEATURE_DIM,) or not np.isfinite(values).all():
            raise ValueError("Feature vector must have 78 finite numbers")
        if split not in SPLITS or sample_id not in expected or expected[sample_id]["split"] != split:
            raise ValueError("Feature sample ID/split differs from frozen dataset")
        if row["sampleSha256"] != expected[sample_id]["sha256"] or row["labels"] != expected[sample_id]["labels"] \
            or row["groupId"] != expected[sample_id]["groupId"] or row["labelSource"] != expected[sample_id]["labelSource"]:
            raise ValueError("Feature hash/labels/group/provenance differ from dataset")
        if any(row["labels"][axis] not in {"yes", "no", "unknown"} for axis in AXES):
            raise ValueError("Invalid label")
        group = row["groupId"]
        if not group or groups.setdefault(group, split) != split or hashes.setdefault(row["sampleSha256"], split) != split:
            raise ValueError("Scene group or exact image crosses split")
    if seen != set(expected):
        raise ValueError("Feature batch must include every frozen dataset photo exactly once")
    for split in ["train", "validation", "evaluation"]:
        if not any(row["split"] == split for row in records):
            raise ValueError(f"Missing {split} features")
    evidence = {"featureBatch": file_record(path), "featureSchema": schema_record,
        "datasetId": batch["dataset"]["datasetId"], "originalDatasetManifest": batch["dataset"]["originalManifest"],
        "imageSetSha256": batch["dataset"]["imageSetSha256"], "browserSource": batch["source"],
        "actualBrowserEnvironment": batch["environment"], "provider": batch["provider"], "uniquePhotos": len(records),
        "counts": {split: sum(row["split"] == split for row in records) for split in SPLITS},
        "groupDisjoint": True, "exactImageHashDisjoint": True, "baseModels": batch["preparation"]["assets"],
        "sourceChangedPreflightException": source_preflight,
        "interpretation": "Frozen pretrained YOLO coordinates only; no human focus or temporal-state ground truth"}
    return records, evidence


def fit_normalization(records):
    train = [row for row in records if row["split"] == "train"]
    if not train:
        raise ValueError("No train rows")
    values = np.asarray([row["features"] for row in train], dtype=np.float32)
    mean = values.mean(0, dtype=np.float64).astype(np.float32)
    scale = np.maximum(values.std(0, dtype=np.float64), .05).astype(np.float32)
    return torch.from_numpy(mean), torch.from_numpy(scale)


def sigmoid(logits):
    values = np.asarray(logits, dtype=np.float64)
    positive = values >= 0
    result = np.empty_like(values)
    result[positive] = 1 / (1 + np.exp(-values[positive]))
    exponents = np.exp(values[~positive])
    result[~positive] = exponents / (1 + exponents)
    return result


def axis_metric(probabilities, samples, axis, threshold):
    index = AXES.index(axis)
    known = [i for i, sample in enumerate(samples) if sample["labels"][axis] != "unknown"]
    expected = np.array([samples[i]["labels"][axis] == "yes" for i in known], dtype=bool)
    predicted = np.array([probabilities[i, index] >= threshold for i in known], dtype=bool)
    p, n = int(expected.sum()), int((~expected).sum())
    tp, tn = int((expected & predicted).sum()), int((~expected & ~predicted).sum())
    fp, fn = int((~expected & predicted).sum()), int((expected & ~predicted).sum())
    recalls = ([tp / p] if p else []) + ([tn / n] if n else [])
    return {"known": len(known), "unknownGroundTruth": len(samples) - len(known), "positives": p, "negatives": n,
        "matches": tp + tn, "accuracy": (tp + tn) / len(known) if known else None,
        "balancedAccuracy": sum(recalls) / len(recalls) if recalls else None, "bothClassesSupported": bool(p and n),
        "confusion": {"tp": tp, "tn": tn, "fp": fp, "fn": fn}}


def metrics(logits, samples, thresholds):
    probabilities = sigmoid(logits)
    axes = {axis: axis_metric(probabilities, samples, axis, thresholds[axis]) for axis in AXES}
    supported = [item["balancedAccuracy"] for item in axes.values() if item["bothClassesSupported"]]
    return {"uniquePhotos": len(samples), "axes": axes,
        "macroBalancedAccuracyBothClasses": sum(supported) / len(supported) if supported else None,
        "selectionAxesWithBothClasses": sum(item["bothClassesSupported"] for item in axes.values())}


def choose_thresholds(logits, validation):
    if not validation or any(row["split"] != "validation" for row in validation):
        raise ValueError("Threshold calibration accepts validation only")
    probabilities = sigmoid(logits)
    thresholds, evidence = {}, {}
    for axis in AXES:
        candidates = [(float(value), axis_metric(probabilities, validation, axis, float(value))) for value in np.round(np.arange(.1, .901, .05), 2)]
        supported = [pair for pair in candidates if pair[1]["balancedAccuracy"] is not None]
        if not supported:
            thresholds[axis], evidence[axis] = .5, {"status": "no-known-validation-labels", "threshold": .5}
            continue
        threshold, selected = max(supported, key=lambda pair: (pair[1]["balancedAccuracy"], -abs(pair[0] - .5), -pair[0]))
        thresholds[axis] = threshold
        evidence[axis] = {"threshold": threshold, "metric": selected, "candidateCount": len(candidates),
            "tieBreak": "closest to 0.5, then lower threshold", "singleClassWarning": not selected["bothClassesSupported"]}
    return thresholds, evidence


class NormalizedHead(nn.Module):
    def __init__(self, kind, mean, scale):
        super().__init__()
        if kind not in {"linear", "mlp32"}:
            raise ValueError(kind)
        self.register_buffer("mean", mean.clone())
        self.register_buffer("scale", scale.clone())
        self.head = nn.Linear(FEATURE_DIM, len(AXES)) if kind == "linear" else nn.Sequential(nn.Linear(FEATURE_DIM, 32), nn.ReLU(), nn.Linear(32, len(AXES)))

    def forward(self, features):
        return self.head((features - self.mean) / self.scale)


def masked_loss(logits, targets, mask, positive_weights=None):
    values = nn.functional.binary_cross_entropy_with_logits(logits, targets, reduction="none", pos_weight=positive_weights)
    return (values * mask).sum() / mask.sum().clamp_min(1)


def train_candidate(train, validation, kind, mean, scale, seed, max_epochs, patience):
    if any(row["split"] != "train" for row in train) or any(row["split"] != "validation" for row in validation):
        raise ValueError("Only train fits weights and validation selects checkpoint")
    torch.manual_seed(seed)
    model = NormalizedHead(kind, mean, scale).cpu()
    baseline = copy.deepcopy(model).eval()
    train_values = torch.tensor([row["features"] for row in train], dtype=torch.float32)
    validation_values = torch.tensor([row["features"] for row in validation], dtype=torch.float32)
    targets, mask = labels(train)
    validation_targets, validation_mask = labels(validation)
    if not mask.sum() or not validation_mask.sum():
        raise ValueError("Known train and validation labels required")
    positives, negatives = (targets * mask).sum(0), ((1 - targets) * mask).sum(0)
    positive_weights = torch.where((positives > 0) & (negatives > 0), (negatives / positives.clamp_min(1)).clamp(.25, 4), torch.ones_like(positives))
    rate = .01 if kind == "linear" else .003
    optimizer = torch.optim.AdamW(model.parameters(), lr=rate, weight_decay=.01)
    best_key, best_state, best_epoch, history, stale = (-math.inf, -math.inf), None, None, [], 0
    start = time.perf_counter()
    for epoch in range(1, max_epochs + 1):
        model.train(); optimizer.zero_grad(set_to_none=True)
        loss = masked_loss(model(train_values), targets, mask, positive_weights); loss.backward()
        nn.utils.clip_grad_norm_(model.parameters(), 5); optimizer.step(); model.eval()
        with torch.inference_mode():
            validation_logits = model(validation_values)
            validation_loss = float(masked_loss(validation_logits, validation_targets, validation_mask))
        thresholds, _ = choose_thresholds(validation_logits.numpy(), validation)
        score = metrics(validation_logits.numpy(), validation, thresholds)["macroBalancedAccuracyBothClasses"]
        if score is None or not math.isfinite(validation_loss):
            raise ValueError("Selection requires both-class validation support and finite loss")
        key = (score, -validation_loss)
        history.append({"epoch": epoch, "trainLoss": float(loss.detach()), "validationLoss": validation_loss,
            "validationMacroBalancedAccuracyBothClasses": score, "thresholds": thresholds})
        if key[0] > best_key[0] + 1e-12 or (abs(key[0] - best_key[0]) <= 1e-12 and key[1] > best_key[1] + 1e-6):
            best_key, best_state, best_epoch, stale = key, copy.deepcopy(model.state_dict()), epoch, 0
        else:
            stale += 1
        if stale >= patience:
            break
    model.load_state_dict(best_state); model.eval()
    with torch.inference_mode():
        logits = model(validation_values).numpy()
    thresholds, calibration = choose_thresholds(logits, validation)
    return model, baseline, thresholds, {"kind": kind, "seed": seed, "maxEpochs": max_epochs, "epochsRun": len(history),
        "bestEpoch": best_epoch, "selectionRule": "validation macro balanced accuracy on both-class axes; tie lower validation BCE",
        "bestValidationBalancedAccuracy": best_key[0], "bestValidationLoss": -best_key[1], "patience": patience,
        "optimizer": "AdamW", "learningRate": rate, "weightDecay": .01, "positiveWeightsTrainOnly": positive_weights.tolist(),
        "normalizationFitSplit": "train only", "unknownGroundTruthMasked": True, "trainingSeconds": time.perf_counter() - start,
        "history": history, "calibration": calibration, "headParameterCount": sum(parameter.numel() for parameter in model.parameters())}


def prediction_rows(logits, samples, thresholds, model_id, phase):
    probabilities, rows = sigmoid(logits), []
    for sample, values, scores in zip(samples, logits, probabilities):
        rows.append({"modelId": model_id, "phase": phase, "sampleId": sample["sampleId"], "split": sample["split"],
            "groupId": sample["groupId"], "sampleSha256": sample["sampleSha256"], "labelSource": sample["labelSource"],
            "labels": sample["labels"], "logits": values.tolist(), "probabilities": dict(zip(AXES, scores.tolist())),
            "observations": {axis: "yes" if scores[index] >= thresholds[axis] else "no" for index, axis in enumerate(AXES)}})
    return rows


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--features", type=Path, required=True)
    parser.add_argument("--schema", type=Path, default=Path(".local/vision-classifiers-v1/web-runner/feature-schema.json"))
    parser.add_argument("--source-change-proof", type=Path, default=None,
        help="Training-input-only exception; requires exact reconstructed source plus byte-identical feature path evidence")
    parser.add_argument("--output", type=Path, default=Path(".local/vision-classifiers-v1/web-runner/features-training"))
    parser.add_argument("--export", type=Path, default=Path(".local/vision-classifiers-v1/training/export/yolo-feature-heads"))
    parser.add_argument("--seed", type=int, default=20261012)
    parser.add_argument("--max-epochs", type=int, default=600)
    parser.add_argument("--patience", type=int, default=60)
    args = parser.parse_args()
    start = time.perf_counter(); torch.set_num_threads(4); torch.use_deterministic_algorithms(True)
    records, evidence = read_features(args.features, args.schema, args.source_change_proof)
    splits = {name: [row for row in records if row["split"] == name] for name in SPLITS}
    mean, scale = fit_normalization(records)
    args.output.mkdir(parents=True, exist_ok=True); args.export.mkdir(parents=True, exist_ok=True)
    save_json(args.output / "input-evidence.json", evidence)
    np.savez_compressed(args.output / "train-only-normalization.npz", mean=mean.numpy(), scale=scale.numpy())
    candidates, exported_models, fitted = [], [], []
    for kind in ["linear", "mlp32"]:
        model_id = f"yolo26-features-{kind}"
        model, baseline, thresholds, training = train_candidate(splits["train"], splits["validation"], kind, mean, scale, args.seed, args.max_epochs, args.patience)
        fitted.append((model_id, kind, model, baseline, thresholds, training))
    selected_fit = max(fitted, key=lambda item: (item[5]["bestValidationBalancedAccuracy"], -item[5]["bestValidationLoss"], -item[5]["headParameterCount"]))
    selected = selected_fit[0]
    save_json(args.output / "selection-before-evaluation.json", {"recordedAt": time.time(), "selectedByValidation": selected,
        "rule": "validation macro balanced accuracy on both-class axes; tie lower validation BCE then fewer parameters",
        "evaluationOrExternalPredictionsComputed": False,
        "candidates": [{"modelId": item[0], "bestEpoch": item[5]["bestEpoch"],
            "bestValidationBalancedAccuracy": item[5]["bestValidationBalancedAccuracy"], "bestValidationLoss": item[5]["bestValidationLoss"],
            "thresholds": item[4], "headParameterCount": item[5]["headParameterCount"]} for item in fitted]})
    for model_id, kind, model, baseline, thresholds, training in fitted:
        values = torch.tensor([row["features"] for row in records], dtype=torch.float32)
        with torch.inference_mode():
            reference_logits = model(values).numpy(); baseline_logits = baseline(values).numpy()
        metrics_after, metrics_before = {}, {}
        for split, rows in splits.items():
            indexes = [index for index, row in enumerate(records) if row["split"] == split]
            if rows:
                metrics_after[split] = metrics(reference_logits[indexes], rows, thresholds)
                metrics_before[split] = metrics(baseline_logits[indexes], rows, dict.fromkeys(AXES, .5))
        checkpoint = args.output / "checkpoints" / f"{model_id}.pt"; checkpoint.parent.mkdir(parents=True, exist_ok=True)
        if checkpoint.exists():
            raise ValueError(f"Refuse checkpoint overwrite: {checkpoint}")
        torch.save({"modelId": model_id, "state_dict": model.state_dict(), "featureVersion": FEATURE_VERSION,
            "schemaSha256": evidence["featureSchema"]["sha256"], "kind": kind, "thresholds": thresholds, "seed": args.seed}, checkpoint)
        export = args.export / f"{model_id}.onnx"
        if export.exists():
            raise ValueError(f"Refuse ONNX overwrite: {export}")
        torch.onnx.export(model, values[:1], str(export), input_names=["features"], output_names=["logits"], opset_version=17, dynamo=False)
        onnx.checker.check_model(onnx.load(str(export)))
        session_options = ort.SessionOptions(); session_options.intra_op_num_threads = 1; session_options.inter_op_num_threads = 1
        session = ort.InferenceSession(str(export), sess_options=session_options, providers=["CPUExecutionProvider"])
        logits, timings = [], []
        for row, input_values in zip(records, values.numpy()):
            inferred_at = time.perf_counter(); result = session.run(["logits"], {"features": input_values[None]})[0]
            timings.append({"sampleId": row["sampleId"], "inferenceMs": (time.perf_counter() - inferred_at) * 1000,
                "inputSha256": hashlib.sha256(input_values.tobytes()).hexdigest()}); logits.append(result)
        onnx_logits = np.concatenate(logits)
        maximum_error = float(np.max(np.abs(reference_logits - onnx_logits)))
        if not np.allclose(reference_logits, onnx_logits, atol=2e-5, rtol=2e-5):
            raise ValueError(f"ONNX parity failed: {maximum_error}")
        reference_path = args.output / "reference" / f"{model_id}.json"
        reference_rows = prediction_rows(reference_logits, records, thresholds, model_id, "python-reference")
        for row, timing in zip(reference_rows, timings):
            row["inputSha256"] = timing["inputSha256"]
        save_json(reference_path, {"modelId": model_id, "rows": reference_rows, "onnxTimingRows": timings,
            "maxAbsLogitErrorAllImages": maximum_error, "rawFeatures": [row["features"] for row in records]})
        save_json(args.output / "predictions" / f"{model_id}.json", {"before": prediction_rows(baseline_logits, records, dict.fromkeys(AXES, .5), model_id, "before-head-training"), "after": reference_rows})
        result = {"modelId": model_id, "training": training, "thresholds": thresholds, "trainedMetrics": metrics_after,
            "baselineMetrics": metrics_before, "onnx": file_record(export), "checkpoint": file_record(checkpoint),
            "reference": file_record(reference_path), "pythonOnnxMaxAbsLogitErrorAllImages": maximum_error,
            "parameterCount": training["headParameterCount"], "normalizationBufferFloats": FEATURE_DIM * 2,
            "baseYoloModelBytes": sum(asset["bytes"] for asset in evidence["baseModels"]),
            "fullPipelineModelBytes": sum(asset["bytes"] for asset in evidence["baseModels"]) + export.stat().st_size}
        candidates.append(result); save_json(args.output / "candidates" / f"{model_id}.json", result)
        exported_models.append({"modelId": model_id, "inputKind": "features", "onnx": file_record(export),
            "inputName": "features", "outputName": "logits", "inputShape": [1, FEATURE_DIM], "axes": AXES,
            "thresholds": thresholds, "abstention": None,
            "calibration": {"split": "validation", "method": "per-axis balanced-accuracy grid (0.1:0.05:0.9)", "details": training["calibration"],
                "warning": "Sigmoid outputs are scores, not probability calibration; no abstention fitted"},
            "metadata": {"architecture": "custom-numeric-head", "headKind": kind, "featureVersion": FEATURE_VERSION,
                "featureSchemaSha256": evidence["featureSchema"]["sha256"], "featureInputFrom": "YOLO26n detect+pose frozen pretrained",
                "trainedOn": "train only", "selectedOn": "validation only", "headParameterCount": training["headParameterCount"],
                "labelSource": "Agent synthetic labels for fitting; prior external labels not used for tuning",
                "licensing": "Custom head; YOLO prerequisite remains subject to Ultralytics AGPL-3.0 obligations"}})
        print(f"TRAINED {model_id}: val balancedAcc={training['bestValidationBalancedAccuracy']:.4f}, ONNX={export.stat().st_size} bytes, max parity error={maximum_error:.3g}", flush=True)
    for model in exported_models:
        model["metadata"]["selectedByValidation"] = model["modelId"] == selected
    save_json(args.output / "models.json", {"schemaVersion": 1, "models": exported_models, "selectedByValidation": selected})
    peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    result = {"schemaVersion": 1, "status": "TRAINED_AND_NATIVE_ONNX_PARITY_PASS_BROWSER_PENDING", "selectedByValidation": selected,
        "selectionRule": "validation macro balanced accuracy on both-class axes; tie lower validation BCE then fewer parameters",
        "candidates": candidates, "dataset": evidence, "source": [file_record(Path(__file__))],
        "environment": {"python": sys.version, "torch": torch.__version__, "onnx": onnx.__version__, "onnxruntime": ort.__version__,
            "platform": platform.platform(), "cpuThreads": torch.get_num_threads(), "seed": args.seed,
            "peakRssBytesWholePythonProcess": int(peak if sys.platform == "darwin" else peak * 1024)},
        "elapsedSeconds": time.perf_counter() - start,
        "limitations": ["Actual tablet inference, battery, thermals and VRAM unmeasured", "Validation/test synthetic labels are agent references", "Python timing and process RSS are not browser or tablet measurements", "Small corpus selection may overfit validation"]}
    save_json(args.output / "training-result.json", result)
    print(json.dumps({"status": result["status"], "selected": selected, "elapsedSeconds": result["elapsedSeconds"]}), flush=True)


if __name__ == "__main__":
    main()
