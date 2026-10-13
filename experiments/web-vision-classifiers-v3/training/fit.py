"""Fit equal-size control/diversity arms and seal selection before test access."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
from pathlib import Path

sys.dont_write_bytecode = True
from contract import ARMS, MODEL_IDS, now, record, save_json, select_primary, source_records, validate_arm_image_evidence, validate_arm_manifests, verify_record


def fit(args):
    # Heavy dependencies are imported only when an explicit fit command runs.
    from shared import core, training
    import numpy as np
    import torch

    if args.output.exists():
        raise ValueError("Use a new output directory; previous attempts are immutable")
    core.set_seed(20261012)
    started_at, started = now(), time.perf_counter()
    sources = source_records()
    protocol, parity = record(args.protocol), record(args.parity_criteria)
    if protocol["sha256"] != args.expected_protocol_sha:
        raise ValueError("Protocol SHA differs")
    criteria = json.loads(args.parity_criteria.read_text())
    if criteria.get("protocolSha256") != protocol["sha256"] or criteria.get("precision") != "fp32" or not criteria.get("frozenBeforeEvaluation"):
        raise ValueError("Parity criteria do not match the v3 protocol")
    for key, expected in {"atol": 0.001, "rtol": 0.001, "requireIdenticalDecisions": True, "requireExactInputSha256": True,
                          "requireFiniteLogits": True, "requireNonconstantAcrossDifferentImages": True}.items():
        if criteria.get(key) != expected:
            raise ValueError(f"Unexpected frozen parity requirement: {key}")
    paths = {"control": args.control_manifest, "diverse": args.diverse_manifest}
    expected = {"control": args.expected_control_sha, "diverse": args.expected_diverse_sha}
    manifests = {arm: json.loads(path.read_text()) for arm, path in paths.items()}
    v2_selection_record = record(args.v2_selection)
    v2_seal_record = record(args.v2_selection.parent / "selection-seal.json")
    v2_seal = json.loads(Path(v2_seal_record["path"]).read_text())
    if v2_seal["selection"] != v2_selection_record:
        raise ValueError("v2 lineage selection differs from its immutable seal")
    v2_selection = json.loads(args.v2_selection.read_text())
    v2_manifest_path = Path(v2_selection["dataset"]["manifest"]["path"])
    verify_record(v2_selection["dataset"]["manifest"])
    design = validate_arm_manifests(manifests, json.loads(v2_manifest_path.read_text()))
    samples, datasets = {}, {}
    for arm in ARMS:
        _, samples[arm], datasets[arm] = core.read_manifest(paths[arm], {"train", "validation"}, {"train", "validation"})
        if datasets[arm]["manifest"]["sha256"] != expected[arm]:
            raise ValueError(f"Unexpected {arm} manifest SHA")
    design.update(validate_arm_image_evidence(datasets, v2_selection["dataset"]))
    args.output.mkdir(parents=True)
    save_json(args.output / "fit-start.json", {"startedAt": started_at, "protocol": protocol, "parityCriteria": parity,
                                              "sourceRecords": sources, "datasets": datasets, "design": design,
                                              "heldoutInferencePerformed": False, "v2Selection": v2_selection_record,
                                              "v2SelectionSeal": v2_seal_record}, exclusive=True)
    backbone, feature_count, provenance = core.encoder("efficientnet_b0")
    feature_cache, cache_events = {}, []

    def features_for(arm, split, variants):
        selected = [sample for sample in samples[arm] if sample["split"] == split]
        image_records = {row["sampleId"]: row for row in datasets[arm]["imageRecords"]}
        features, expanded = [], []
        with torch.inference_mode():
            for augmentation in variants:
                for sample in selected:
                    key = (image_records[sample["sampleId"]]["sha256"], augmentation)
                    hit = key in feature_cache
                    begin = time.perf_counter()
                    if not hit:
                        images = core.image_tensor(sample["path"], 1, augmentation)
                        feature_cache[key] = backbone(images).reshape(1, -1).clone()
                    features.append(feature_cache[key])
                    expanded.append(sample)
                    cache_events.append({"arm": arm, "split": split, "sampleId": sample["sampleId"], "augmentation": augmentation,
                                         "imageSha256": key[0], "cacheHit": hit, "elapsedMs": (time.perf_counter() - begin) * 1000})
        return torch.cat(features), expanded

    candidates, entries = [], []
    for arm in ARMS:
        model_id = MODEL_IDS[arm]
        train_features, expanded_train = features_for(arm, "train", (0, 1, 2, 3))
        validation_features, validation_samples = features_for(arm, "validation", (0,))
        mean, scale = train_features.mean(0), train_features.std(0, correction=0).clamp_min(0.05)
        normalized_train, normalized_validation = (train_features - mean) / scale, (validation_features - mean) / scale
        head, details = training.train_head(normalized_train, expanded_train, normalized_validation, validation_samples, 20261012, 300, 40)
        with torch.inference_mode():
            logits = head(normalized_validation).numpy()
        thresholds, calibration = core.choose_thresholds(logits, validation_samples)
        validation_metrics = core.metrics(logits, validation_samples, thresholds)
        gate = core.validation_gate(validation_metrics)
        model = core.ImageClassifier(backbone, head, mean, scale, 1).eval()
        checkpoint_path = args.output / "checkpoints" / f"{model_id}.pt"
        checkpoint_path.parent.mkdir(parents=True, exist_ok=True)
        torch.save({"modelId": model_id, "arm": arm, "architecture": "efficientnet_b0", "viewCount": 1,
                    "featureCount": feature_count, "state_dict": model.state_dict(), "thresholds": thresholds,
                    "axes": core.AXES, "encoderProvenance": provenance}, checkpoint_path)
        exported = core.export_onnx(model, args.output / "export" / f"{model_id}.onnx", core.image_tensor(validation_samples[0]["path"], 1))
        feature_path = args.output / "features" / f"{model_id}.npz"
        feature_path.parent.mkdir(parents=True, exist_ok=True)
        np.savez_compressed(feature_path, train=train_features.numpy(), validation=validation_features.numpy(),
                            feature_mean=mean.numpy(), feature_scale=scale.numpy(),
                            train_sample_ids=np.array([sample["sampleId"] for sample in expanded_train]),
                            validation_sample_ids=np.array([sample["sampleId"] for sample in validation_samples]))
        entry = {"modelId": model_id, "inputKind": "image", "onnx": {key: exported[key] for key in ["path", "bytes", "sha256"]},
                 "inputName": "images", "outputName": "logits", "inputShape": [1, 3, 224, 224], "outputShape": [1, 4],
                 "axes": core.AXES, "preprocess": {**core.PREPROCESS, "views": [{"kind": "full"}], "orientation": "EXIF transpose before crop"},
                 "thresholds": thresholds, "abstention": None,
                 "calibration": {"split": "new validation24 only", "method": "axis-wise balanced-accuracy threshold grid", "details": calibration,
                                 "note": "Scores are not calibrated probabilities; no abstention or test tuning"},
                 "metadata": {"architecture": "efficientnet_b0", "viewCount": 1, "arm": arm, "headKind": "mlp128",
                              "encoderProvenance": provenance, "headParameterCount": details["headParameterCount"],
                              "totalParameterCount": sum(parameter.numel() for parameter in model.parameters()), "protocol": protocol,
                              "parityCriteria": parity, "fittingSplit": "arm train136 only", "selectionSplit": "common new validation24 only"}}
        candidate = {"modelId": model_id, "arm": arm, "training": details, "thresholds": thresholds,
                     "validationMetrics": validation_metrics, "validationGroupMetrics": core.group_metrics(logits, validation_samples, thresholds),
                     "validationGate": gate, "checkpoint": record(checkpoint_path), "onnx": exported,
                     "features": record(feature_path), "normalizationFitSplit": "arm train136 including train-only augmentation"}
        candidates.append(candidate)
        entries.append(entry)
        save_json(args.output / "candidates" / f"{model_id}.json", candidate)
        save_json(args.output / "validation" / f"{model_id}.json", {"modelId": model_id, "rows": core.prediction_rows(logits, validation_samples, model_id, thresholds)})
        print(f"FITTED {model_id}: validation BCE={details['bestValidationLoss']:.8f}, meanBA={gate['threeBehaviorMeanBalancedAccuracy']}, gate={gate['passed']}", flush=True)
    for arm in ARMS:
        _, _, current = core.read_manifest(paths[arm], {"train", "validation"}, {"train", "validation"})
        if current != datasets[arm]:
            raise ValueError("Arm data changed during fitting")
    for item in [protocol, parity, v2_selection_record, v2_seal_record] + sources["v3"] + sources["readOnlyV2Dependencies"]:
        verify_record(item)
    decision = select_primary(candidates)
    for entry in entries:
        entry["metadata"]["selectedByValidation"] = entry["modelId"] == decision["selectedModelId"]
    save_json(args.output / "export" / "manifest.json", {"schemaVersion": 1, "models": entries})
    selection = {"schemaVersion": 1, "status": "FROZEN_BEFORE_HELDOUT_INFERENCE", "frozenAt": now(), "startedAt": started_at,
                 "sourceRecords": sources, "protocol": protocol, "parityCriteria": parity, "parityPolicy": criteria,
                 "datasets": datasets, "design": design, "v2Selection": v2_selection_record, "v2SelectionSeal": v2_seal_record, **decision,
                 "allModels": entries, "selected": [entry for entry in entries if entry["modelId"] == decision["selectedModelId"]],
                 "allCheckpoints": [candidate["checkpoint"] for candidate in candidates],
                 "candidateRecords": [record(args.output / "candidates" / f"{candidate['modelId']}.json") for candidate in candidates],
                 "modelManifest": record(args.output / "export" / "manifest.json"), "heldoutInferencePerformed": False,
                 "priorValidationUsedForSelection": False}
    save_json(args.output / "final-selection.json", selection, exclusive=True)
    save_json(args.output / "selection-seal.json", {"sealedAt": now(), "selection": record(args.output / "final-selection.json"),
                                                   "heldoutInferencePerformed": False, "writePolicy": "exclusive creation, flush+fsync"}, exclusive=True)
    save_json(args.output / "fit-result.json", {"status": "PASS_V3_ARMS_FIT_AND_PRE_HELDOUT_SEAL", "startedAt": started_at, "finishedAt": now(),
                                               "elapsedSeconds": time.perf_counter() - started, **decision, "candidates": candidates,
                                               "featureCache": {"key": "image SHA and augmentation, fixed encoder/preprocess", "uniqueEntries": len(feature_cache), "events": cache_events},
                                               "environment": core.environment(), "heldoutInferencePerformed": False,
                                               "selectionSeal": record(args.output / "selection-seal.json")})
    print(f"PASS_V3_ARMS_FIT_AND_PRE_HELDOUT_SEAL selected={decision['selectedModelId']}", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--control-manifest", type=Path, required=True)
    parser.add_argument("--diverse-manifest", type=Path, required=True)
    parser.add_argument("--expected-control-sha", required=True)
    parser.add_argument("--expected-diverse-sha", required=True)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--expected-protocol-sha", required=True)
    parser.add_argument("--parity-criteria", type=Path, required=True)
    parser.add_argument("--v2-selection", type=Path, default=Path(".local/vision-classifiers-v2/training/run1/final-selection.json"))
    parser.add_argument("--output", type=Path, required=True)
    fit(parser.parse_args())


if __name__ == "__main__":
    main()
