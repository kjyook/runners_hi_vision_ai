"""Fit exactly A/B on train160 + reused validation24, then seal before test."""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import sys
import time
import traceback
from pathlib import Path

sys.dont_write_bytecode = True
from contract import AXES, CONFIG, MODEL_IDS, PARITY, SEED, now, record, save_json, select_primary, source_records, validate_trainval, verify_record


def fit(args):
    from shared import core, training
    from model import batch_logits, compare, from_prefix, prefix_features, tail_features, tensor_records
    from tail import gradient_smoke, train_tail
    import numpy as np
    import torch

    core.set_seed(SEED)
    started_at, started = now(), time.perf_counter()
    sources = source_records()
    protocol, manifest_record, seal_record = record(args.protocol), record(args.manifest), record(args.trainval_seal)
    if protocol["sha256"] != args.expected_protocol_sha or manifest_record["sha256"] != args.expected_manifest_sha:
        raise ValueError("Protocol or manifest SHA differs from parent's GO")
    seal = json.loads(args.trainval_seal.read_text())
    if seal["protocolSha256"] != protocol["sha256"] or seal["manifestSha256"] != manifest_record["sha256"]:
        raise ValueError("Train/validation seal differs")
    if Path(seal["protocolPath"]).resolve() != args.protocol.resolve() or Path(seal["manifestPath"]).resolve() != args.manifest.resolve():
        raise ValueError("Train/validation seal points elsewhere")
    originals = []
    for item in seal["sourceManifests"]:
        verify_record(item)
        originals.append(json.loads(Path(item["path"]).read_text()))
    manifest = json.loads(args.manifest.read_text())
    design = validate_trainval(manifest, originals)
    _, samples, dataset = core.read_manifest(args.manifest, {"train", "validation"}, {"train", "validation"})
    if dataset["manifest"] != manifest_record:
        raise ValueError("Manifest changed while checking it")
    lineage_selection = record(args.v3_selection)
    lineage_seal = record(args.v3_selection.parent / "selection-seal.json")
    old_seal = json.loads(Path(lineage_seal["path"]).read_text())
    if old_seal["selection"] != lineage_selection:
        raise ValueError("v3 selection is not the original sealed selection")
    old_selection = json.loads(args.v3_selection.read_text())
    if sources["readOnlyV2Dependencies"] != old_selection["sourceRecords"]["readOnlyV2Dependencies"]:
        raise ValueError("Read-only v2 dependencies differ from v3 source freeze")
    parity_record = record(args.parity_criteria)
    if parity_record["sha256"] != args.expected_parity_sha:
        raise ValueError("Parity criteria SHA differs from parent's GO")
    parity = json.loads(args.parity_criteria.read_text())
    for key, expected in {**PARITY, "protocolSha256": protocol["sha256"]}.items():
        if parity.get(key) != expected:
            raise ValueError(f"Parity criteria differ: {key}")
    save_json(args.output / "fit-start.json", {"startedAt": started_at, "command": [sys.executable, *sys.argv],
              "protocol": protocol, "trainvalSeal": seal_record, "datasets": dataset, "design": design,
              "sourceRecords": sources, "config": CONFIG, "parityCriteria": parity_record,
              "v3Selection": lineage_selection, "v3SelectionSeal": lineage_seal,
              "unitTestEvidence": record(args.unit_evidence), "heldoutManifestRead": False,
              "heldoutInferencePerformed": False, "environmentBefore": core.environment()})

    backbone, feature_count, provenance = core.encoder("efficientnet_b0")
    pretrained_records = tensor_records(backbone.state_dict())
    train_samples = [sample for sample in samples if sample["split"] == "train"]
    validation_samples = [sample for sample in samples if sample["split"] == "validation"]
    prefix_sets, feature_sets, expanded_sets, input_rows, prefix_parity = {}, {}, {}, [], []
    extraction_start = time.perf_counter()
    for split, selected, variants in [("train", train_samples, CONFIG["augmentationVariants"]), ("validation", validation_samples, [0])]:
        prefixes, features, expanded = [], [], []
        with torch.no_grad():
            for augmentation in variants:
                for index, sample in enumerate(selected):
                    begin = time.perf_counter()
                    image = core.image_tensor(sample["path"], 1, augmentation)
                    input_sha = hashlib.sha256(image.numpy().tobytes()).hexdigest()
                    prefix = prefix_features(backbone, image)
                    feature = tail_features(backbone, prefix)
                    if list(prefix.shape) != [1, 192, 7, 7] or list(feature.shape) != [1, 1280] or not torch.isfinite(prefix).all() or not torch.isfinite(feature).all():
                        raise ValueError("Invalid prefix cache")
                    if index in {0, len(selected) // 2, len(selected) - 1}:
                        prefix_parity.append({"sampleId": sample["sampleId"], "augmentation": augmentation,
                                              **compare(feature, backbone(image), 1e-5, 1e-5, "prefix+tail versus full encoder")})
                    prefixes.append(prefix.detach().clone())
                    features.append(feature.detach().clone())
                    expanded.append(sample)
                    input_rows.append({"sampleId": sample["sampleId"], "split": split, "augmentation": augmentation,
                                       "imageSha256": sample["sha256"], "inputSha256": input_sha,
                                       "elapsedMs": (time.perf_counter() - begin) * 1000})
        prefix_sets[split], feature_sets[split], expanded_sets[split] = torch.cat(prefixes), torch.cat(features), expanded
        print(f"CACHED {split} rows={len(expanded)} prefixShape={list(prefix_sets[split].shape)}", flush=True)
    if tensor_records(backbone.state_dict()) != pretrained_records:
        raise ValueError("Encoder changed while building frozen cache")
    cache_path = args.output / "prefix-and-features.npz"
    np.savez_compressed(cache_path, train_prefix=prefix_sets["train"].numpy(), validation_prefix=prefix_sets["validation"].numpy(),
                        train_features=feature_sets["train"].numpy(), validation_features=feature_sets["validation"].numpy(),
                        train_sample_ids=np.array([s["sampleId"] for s in expanded_sets["train"]]),
                        validation_sample_ids=np.array([s["sampleId"] for s in validation_samples]))
    with np.load(cache_path, allow_pickle=False) as saved:
        if not np.array_equal(saved["train_prefix"], prefix_sets["train"].numpy()) or not np.array_equal(saved["validation_prefix"], prefix_sets["validation"].numpy()):
            raise ValueError("Prefix cache round-trip differs")
    save_json(args.output / "cache-evidence.json", {"cache": record(cache_path), "extractionElapsedSeconds": time.perf_counter() - extraction_start,
              "prefixPayloadBytes": sum(tensor.numel() * tensor.element_size() for tensor in prefix_sets.values()),
              "featurePayloadBytes": sum(tensor.numel() * tensor.element_size() for tensor in feature_sets.values()),
              "inputRows": input_rows, "prefixWholePathParity": prefix_parity,
              "pretrainedEncoderUnchanged": True, "cacheRoundTripExact": True,
              "normalTensorCache": not any(tensor.is_inference() for tensor in prefix_sets.values())})

    mean, scale = feature_sets["train"].mean(0), feature_sets["train"].std(0, correction=0).clamp_min(0.05)
    train_features = (feature_sets["train"] - mean) / scale
    validation_features = (feature_sets["validation"] - mean) / scale
    a_started = time.perf_counter()
    head, a_details = training.train_head(train_features, expanded_sets["train"], validation_features, validation_samples, SEED,
                                          CONFIG["frozen"]["maxEpochs"], CONFIG["frozen"]["patience"])
    a_details.update({"elapsedSeconds": time.perf_counter() - a_started, "gradientClip": 5,
                      "batchSize": len(expanded_sets["train"]), "validationLossDefinition": CONFIG["validationLoss"],
                      "checkpointMinimumDelta": CONFIG["checkpointMinimumDelta"], "device": "cpu", "cpuThreads": 4})
    a = core.ImageClassifier(backbone, head, mean.clone(), scale.clone(), 1).eval()
    if tensor_records(a.encoder.state_dict()) != pretrained_records:
        raise ValueError("A changed the encoder")
    with torch.no_grad():
        epoch_zero_logits = head(validation_features)
        batch_parity = compare(from_prefix(a, prefix_sets["validation"]), epoch_zero_logits, 1e-4, 1e-4, "cached batch versus single extracted validation features")
        image_batch = torch.cat([core.image_tensor(sample["path"], 1) for sample in validation_samples[:4]])
        whole_batch = batch_logits(a, image_batch)
        whole_single = torch.cat([a(image[None]) for image in image_batch])
        whole_batch_parity = compare(whole_batch, whole_single, 1e-4, 1e-4, "full model batch versus individual images")
        whole_epoch_zero = torch.cat([a(core.image_tensor(sample["path"], 1)) for sample in validation_samples])
        whole_epoch_zero_parity = compare(whole_epoch_zero, epoch_zero_logits, 1e-4, 1e-4, "A whole model versus cached head all validation24")
    positive_weights = torch.tensor(a_details["positiveWeightsTrainOnly"], dtype=torch.float32)
    smoke = gradient_smoke(a, prefix_sets["train"][:16], expanded_sets["train"][:16], positive_weights)
    save_json(args.output / "pre-finetune-checks.json", {"status": "PASS_V4_ACTUAL_TRAIN_VALIDATION_PATHS_AND_GRADIENTS",
              "batchCachedParity": batch_parity, "wholeBatchParity": whole_batch_parity,
              "epochZeroWholeModelParity": whole_epoch_zero_parity, "gradientSmoke": smoke,
              "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    print(f"FITTED A bestEpoch={a_details['bestEpoch']} validationBCE={a_details['bestValidationLoss']:.8f}", flush=True)
    b, b_details = train_tail(a, prefix_sets["train"], expanded_sets["train"], prefix_sets["validation"], validation_samples, positive_weights, epoch_zero_logits)
    if not torch.equal(a.feature_mean, b.feature_mean) or not torch.equal(a.feature_scale, b.feature_scale):
        raise ValueError("A/B feature normalization differs")
    if b_details["bestEpoch"] == 0 and tensor_records(a.state_dict()) != tensor_records(b.state_dict()):
        raise ValueError("B epoch-zero state differs from A")

    candidates, entries = [], []
    for arm, model, details in [("frozen", a, a_details), ("tail", b, b_details)]:
        model_id = MODEL_IDS[arm]
        model.eval()
        native, inputs = [], []
        with torch.no_grad():
            for sample in validation_samples:
                tensor = core.image_tensor(sample["path"], 1)
                inputs.append(tensor.numpy())
                native.append(model(tensor).numpy()[0])
        native = np.stack(native)
        thresholds, calibration = core.choose_thresholds(native, validation_samples)
        class_support = {axis: all(any(sample["labels"][axis] == label for sample in validation_samples) for label in ["yes", "no"]) for axis in AXES}
        validation_metrics = core.metrics(native, validation_samples, thresholds)
        gate = core.validation_gate(validation_metrics)
        checkpoint_path = args.output / "checkpoints" / f"{model_id}.pt"
        checkpoint_path.parent.mkdir(parents=True, exist_ok=True)
        torch.save({"modelId": model_id, "arm": arm, "architecture": "efficientnet_b0", "viewCount": 1,
                    "featureCount": feature_count, "state_dict": model.state_dict(), "thresholds": thresholds,
                    "axes": AXES, "encoderProvenance": provenance, "config": CONFIG,
                    "warmStartModelId": MODEL_IDS["frozen"] if arm == "tail" else None}, checkpoint_path)
        export = core.export_onnx(model, args.output / "export" / f"{model_id}.onnx", torch.from_numpy(inputs[0]))
        session = core.session(export["path"])
        onnx_logits = np.stack([session.run(["logits"], {"images": values})[0][0] for values in inputs])
        threshold_values = np.array([thresholds[axis] for axis in AXES])
        mismatches = int(np.any((core.sigmoid(native) >= threshold_values) != (core.sigmoid(onnx_logits) >= threshold_values), axis=1).sum())
        finite = bool(np.isfinite(native).all() and np.isfinite(onnx_logits).all())
        nonconstant = bool(len(np.unique(native, axis=0)) > 1 and len(np.unique(onnx_logits, axis=0)) > 1)
        parity_pass = finite and nonconstant and mismatches == 0 and bool(np.allclose(native, onnx_logits, atol=parity["atol"], rtol=parity["rtol"]))
        reference_path = args.output / "validation" / f"{model_id}.npz"
        reference_path.parent.mkdir(parents=True, exist_ok=True)
        np.savez_compressed(reference_path, inputs=np.stack(inputs), logits=native, onnx_logits=onnx_logits,
                            sample_ids=np.array([sample["sampleId"] for sample in validation_samples]))
        reference_json = reference_path.with_suffix(".json")
        save_json(reference_json, {"modelId": model_id, "rows": [{**row, "inputSha256": hashlib.sha256(inputs[index].tobytes()).hexdigest()}
                   for index, row in enumerate(core.prediction_rows(native, validation_samples, model_id, thresholds))],
                   "maxAbsLogitError": float(np.max(np.abs(native - onnx_logits))), "predictionMismatches": mismatches,
                   "finite": finite, "nonconstant": nonconstant, "parityPassed": parity_pass})
        if not parity_pass:
            raise ValueError(f"Native/ONNX validation parity failed: {model_id}")
        entry = {"modelId": model_id, "inputKind": "image", "onnx": {key: export[key] for key in ["path", "bytes", "sha256"]},
                 "inputName": "images", "outputName": "logits", "inputShape": [1, 3, 224, 224], "outputShape": [1, 4],
                 "axes": AXES, "preprocess": {**core.PREPROCESS, "views": [{"kind": "full"}], "orientation": "EXIF transpose before crop"},
                 "thresholds": thresholds, "abstention": None, "parity": parity,
                 "calibration": {"split": "validation", "selectionCohort": "reused v3 validation24 only",
                                 "method": "axis-wise balanced-accuracy threshold grid", "details": calibration,
                                 "classSupport": class_support, "note": "Scores are not calibrated probabilities; no abstention or test tuning"},
                 "metadata": {"architecture": "efficientnet_b0", "viewCount": 1, "arm": arm, "headKind": "mlp128",
                              "headParameterCount": sum(value.numel() for value in model.head.parameters()),
                              "totalParameterCount": sum(value.numel() for value in model.parameters()),
                              "trainableParameterCount": sum(value.numel() for value in model.parameters() if value.requires_grad),
                              "encoderProvenance": provenance, "protocol": protocol, "parityCriteria": parity_record,
                              "fittingSplit": "union train160 only; 640 deterministic train variants", "selectionSplit": "reused v3 validation24 only"}}
        candidate = {"arm": arm, "modelId": model_id, "training": details, "thresholds": thresholds,
                     "validationMetrics": validation_metrics, "validationGroupMetrics": core.group_metrics(native, validation_samples, thresholds),
                     "validationGate": gate, "allValidationAxesHaveBothClasses": all(class_support.values()),
                     "checkpoint": record(checkpoint_path), "onnx": export, "validationReference": record(reference_path),
                     "validationReferenceJson": record(reference_json), "parityPassed": parity_pass,
                     "maxAbsLogitError": float(np.max(np.abs(native - onnx_logits))), "predictionMismatches": mismatches,
                     "normalizationTensorRecords": tensor_records({"feature_mean": model.feature_mean, "feature_scale": model.feature_scale})}
        candidates.append(candidate)
        entries.append(entry)
        save_json(args.output / "candidates" / f"{model_id}.json", candidate)
        print(f"EXPORTED {model_id} validationMeanBA={gate['threeBehaviorMeanBalancedAccuracy']:.8f} gate={gate['passed']} bytes={export['bytes']}", flush=True)

    _, _, current_dataset = core.read_manifest(args.manifest, {"train", "validation"}, {"train", "validation"})
    if current_dataset != dataset:
        raise ValueError("Train/validation data changed while fitting")
    immutable_files = [protocol, manifest_record, seal_record, parity_record, lineage_selection, lineage_seal]
    immutable_files += sources["v4"] + sources["readOnlyV2Dependencies"] + seal["sourceManifests"]
    immutable_files += list(provenance["artifacts"].values()) + [provenance["lockFile"]]
    for item in immutable_files:
        verify_record(item)
    decision = select_primary(candidates)
    for entry in entries:
        entry["metadata"]["selectedByValidation"] = entry["modelId"] == decision["selectedModelId"]
        entry["metadata"]["reportOnly"] = decision["reportOnly"] and entry["modelId"] == decision["reportModelId"]
    save_json(args.output / "export" / "manifest.json", {"schemaVersion": 1, "models": entries})
    selection = {"schemaVersion": 1, "status": "FROZEN_BEFORE_HELDOUT_INFERENCE", "frozenAt": now(), "startedAt": started_at,
                 "sourceRecords": sources, "protocol": protocol, "trainvalSeal": seal_record, "parityCriteria": parity_record,
                 "parityPolicy": parity, "dataset": dataset, "design": design, "v3Selection": lineage_selection,
                 "v3SelectionSeal": lineage_seal, "config": CONFIG, **decision,
                 "allModels": entries, "selected": [entry for entry in entries if entry["modelId"] == decision["selectedModelId"]],
                 "reportModel": [entry for entry in entries if entry["modelId"] == decision["reportModelId"]],
                 "allCheckpoints": [candidate["checkpoint"] for candidate in candidates],
                 "candidateRecords": [record(args.output / "candidates" / f"{candidate['modelId']}.json") for candidate in candidates],
                 "modelManifest": record(args.output / "export" / "manifest.json"), "heldoutManifestRead": False,
                 "heldoutInferencePerformed": False, "validationPreviouslyUsedByV3": True}
    save_json(args.output / "final-selection.json", selection)
    save_json(args.output / "selection-seal.json", {"sealedAt": now(), "selection": record(args.output / "final-selection.json"),
              "heldoutInferencePerformed": False, "heldoutManifestRead": False, "writePolicy": "exclusive creation, flush+fsync"})
    save_json(args.output / "fit-result.json", {"status": "PASS_V4_AB_FIT_EXPORT_AND_PRE_HELDOUT_SEAL",
              "startedAt": started_at, "finishedAt": now(), "elapsedSeconds": time.perf_counter() - started,
              **decision, "candidates": candidates, "environment": core.environment(), "config": CONFIG,
              "heldoutManifestRead": False, "heldoutInferencePerformed": False,
              "cacheEvidence": record(args.output / "cache-evidence.json"), "preFinetuneChecks": record(args.output / "pre-finetune-checks.json"),
              "selectionSeal": record(args.output / "selection-seal.json")})
    print(f"PASS_V4_AB_FIT_EXPORT_AND_PRE_HELDOUT_SEAL selected={decision['selectedModelId']} report={decision['reportModelId']}", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--expected-manifest-sha", required=True)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--expected-protocol-sha", required=True)
    parser.add_argument("--trainval-seal", type=Path, required=True)
    parser.add_argument("--parity-criteria", type=Path, required=True)
    parser.add_argument("--expected-parity-sha", required=True)
    parser.add_argument("--unit-evidence", type=Path, required=True)
    parser.add_argument("--v3-selection", type=Path, default=Path(".local/vision-classifiers-v3/training/run1/final-selection.json"))
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    try:
        fit(args)
    except Exception as error:
        save_json(args.output / "failure.json", {"status": "FAIL_V4_FIT", "failedAt": now(), "error": str(error),
                  "exception": type(error).__name__, "traceback": traceback.format_exc(), "command": [sys.executable, *sys.argv],
                  "heldoutManifestRead": False, "heldoutInferencePerformed": False})
        raise


if __name__ == "__main__":
    main()
