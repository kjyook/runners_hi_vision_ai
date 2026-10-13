"""Run the frozen v5 search on train/validation only, then seal before test."""

from __future__ import annotations

import argparse
import copy
import json
import sys
import time
import traceback
from pathlib import Path

sys.dont_write_bytecode = True
from contract import (AXES, CONFIG, HEAD_CONFIGS, OLD_MANIFEST, OLD_MANIFEST_SHA, OLD_SELECTION,
                      OLD_SELECTION_SHA, ORDER, PARITY, PARITY_SHA, PROTOCOL_SHA, ROOT, TAIL_CONFIGS,
                      now, pinned, record, references_manifest, save_json, source_records, validate_trainval, verify_record)


def make_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--expected-manifest-sha", required=True)
    parser.add_argument("--trainval-seal", type=Path, required=True)
    parser.add_argument("--expected-seal-sha", required=True)
    parser.add_argument("--dataset-preflight", type=Path, required=True)
    parser.add_argument("--expected-preflight-sha", required=True)
    parser.add_argument("--source-freeze", type=Path, required=True)
    parser.add_argument("--protocol", type=Path, default=ROOT / ".local/vision-classifiers-v5/planning/adopted-protocol-v2.md")
    parser.add_argument("--parity-criteria", type=Path, default=ROOT / ".local/vision-classifiers-v5/planning/parity-criteria-v2.json")
    parser.add_argument("--output", type=Path, required=True)
    return parser


def read_inputs(args):
    protocol = pinned(args.protocol, PROTOCOL_SHA)
    parity_record = pinned(args.parity_criteria, PARITY_SHA)
    parity = json.loads(args.parity_criteria.read_text())
    if any(parity.get(key) != value for key, value in {**PARITY, "protocolSha256": PROTOCOL_SHA}.items()):
        raise ValueError("Parity policy differs")
    sources = source_records()
    freeze_record = record(args.source_freeze)
    freeze = json.loads(args.source_freeze.read_text())
    if freeze["sourceRecords"] != sources or freeze["protocol"] != protocol or freeze["parityCriteria"] != parity_record:
        raise ValueError("Prepared source freeze differs")
    verify_record(freeze["unitEvidence"])
    manifest_record = pinned(args.manifest, args.expected_manifest_sha)
    seal_record = pinned(args.trainval_seal, args.expected_seal_sha)
    preflight_record = pinned(args.dataset_preflight, args.expected_preflight_sha)
    preflight = json.loads(args.dataset_preflight.read_text())
    if not str(preflight.get("status", "")).startswith("PASS") or not references_manifest(preflight, manifest_record):
        raise ValueError("Dataset preflight is not PASS for the exact fitting manifest")
    seal = json.loads(args.trainval_seal.read_text())
    if (seal["protocolSha256"] != PROTOCOL_SHA or seal["manifestSha256"] != manifest_record["sha256"]
            or Path(seal["protocolPath"]).resolve() != args.protocol.resolve()
            or Path(seal["manifestPath"]).resolve() != args.manifest.resolve()):
        raise ValueError("Train/validation seal differs")
    original_record = pinned(OLD_MANIFEST, OLD_MANIFEST_SHA)
    source_manifests = [verify_record(item) for item in seal["sourceManifests"]]
    if original_record not in source_manifests:
        raise ValueError("Seal must include original v4 train/validation manifest")
    if not isinstance(seal.get("excludedIdentities"), list) or not seal["excludedIdentities"]:
        raise ValueError("Label-free exclusion identities required in seal")
    forbidden = seal.get("forbiddenGroupIds", [])
    if len(set(forbidden)) != 6:
        raise ValueError("Exactly six withheld new-test group IDs required")
    original = json.loads(OLD_MANIFEST.read_text())
    manifest = json.loads(args.manifest.read_text())
    design = validate_trainval(manifest, original, seal["excludedIdentities"], set(forbidden))
    return {"protocol": protocol, "parityCriteria": parity_record, "parity": parity,
            "sourceRecords": sources, "sourceFreeze": freeze_record, "unitEvidence": freeze["unitEvidence"],
            "manifest": manifest_record, "trainvalSeal": seal_record, "preflight": preflight_record,
            "sourceManifests": source_manifests, "design": design}, original


def fit(args):
    from artifacts import ValidationArtifacts
    from cache import build_cache, decoded_rgb_evidence
    from model import batch_logits, compare, from_features, from_prefix, state_fingerprint, tensor_records
    from objectives import coefficients
    from selection import select
    from shared import core
    from trainers import gradient_smoke, train_head, train_tail
    import numpy as np
    import torch

    started_at, started = now(), time.perf_counter()
    inputs, original = read_inputs(args)
    _, samples, dataset = core.read_manifest(args.manifest, {"train", "validation"}, {"train", "validation"})
    if dataset["manifest"] != inputs["manifest"]:
        raise ValueError("Manifest changed during preflight")
    if any(record(row["path"])["bytes"] != row["bytes"] for row in samples):
        raise ValueError("Manifest image byte count differs")
    rgb = decoded_rgb_evidence(samples)
    save_json(args.output / "decoded-rgb-evidence.json", rgb)
    old_selection_record = pinned(OLD_SELECTION, OLD_SELECTION_SHA)
    old_selection = json.loads(OLD_SELECTION.read_text())
    old_seal_record = record(OLD_SELECTION.parent / "selection-seal.json")
    old_seal = json.loads(Path(old_seal_record["path"]).read_text())
    if old_seal["selection"] != old_selection_record:
        raise ValueError("Original v4 selection seal differs")
    old_sources = old_selection["sourceRecords"]["v4"] + old_selection["sourceRecords"]["readOnlyV2Dependencies"]
    for item in old_sources:
        verify_record(item)
    baseline_entry = next(entry for entry in old_selection["allModels"] if entry["modelId"] == "v4-union-frozen-eff1")
    baseline_candidate_record = next(item for item in old_selection["candidateRecords"] if Path(item["path"]).name == "v4-union-frozen-eff1.json")
    verify_record(baseline_candidate_record)
    baseline_candidate = json.loads(Path(baseline_candidate_record["path"]).read_text())
    verify_record(baseline_candidate["checkpoint"])
    verify_record(baseline_entry["onnx"])
    if baseline_entry["thresholds"] != dict(zip(AXES, [0.5, 0.85, 0.5, 0.875])):
        raise ValueError("Original R0 thresholds changed")
    core.set_seed(HEAD_CONFIGS[0]["seed"])
    save_json(args.output / "fit-start.json", {"startedAt": started_at, "command": [sys.executable, *sys.argv],
              **inputs, "dataset": dataset, "config": CONFIG, "baselineSelection": old_selection_record,
              "baselineSelectionSeal": old_seal_record, "baselineCheckpoint": baseline_candidate["checkpoint"],
              "baselineOnnx": baseline_entry["onnx"], "environmentBefore": core.environment(),
              "heldoutManifestRead": False, "heldoutInferencePerformed": False})

    backbone, feature_count, provenance = core.encoder("efficientnet_b0")
    if feature_count != 1280 or provenance != baseline_entry["metadata"]["encoderProvenance"]:
        raise ValueError("Pinned pretrained encoder provenance differs from v4")
    encoder_state = state_fingerprint(backbone)
    baseline = core.ImageClassifier(copy.deepcopy(backbone), core.make_head(1280, HEAD_CONFIGS[0]["seed"]),
                                    torch.zeros(1280), torch.ones(1280), 1).eval()
    payload = torch.load(baseline_candidate["checkpoint"]["path"], map_location="cpu", weights_only=True)
    baseline.load_state_dict(payload["state_dict"], strict=True)
    baseline.requires_grad_(False)
    if state_fingerprint(baseline.encoder) != encoder_state:
        raise ValueError("Baseline encoder differs from pinned cache encoder")
    prefixes, features, expanded, validation_inputs, cache = build_cache(backbone, samples, original, args.output)
    train_samples = [row for row in samples if row["split"] == "train"]
    validation = [row for row in samples if row["split"] == "validation"]
    mean, scale = features["train"].mean(0), features["train"].std(0, correction=0).clamp_min(0.05)
    norm_record = tensor_records({"feature_mean": mean, "feature_scale": scale})
    normalized_train, normalized_val = (features["train"] - mean) / scale, (features["validation"] - mean) / scale
    report = ValidationArtifacts(args.output, validation, validation_inputs, inputs["parity"], inputs["protocol"], provenance)
    baseline_details = {"optimizer": None, "epochsRun": 0, "bestEpoch": None, "elapsedSeconds": 0,
                        "sourceCheckpoint": baseline_candidate["checkpoint"], "sourceOnnx": baseline_entry["onnx"],
                        "weightsUnchanged": True, "trainingPerformed": False}
    report.add("R0", baseline, lambda: from_features(baseline, features["validation"]), baseline_details,
               "frozen encoder cache plus original v4 normalization/head", baseline_entry["thresholds"], baseline_entry["onnx"])
    report.add("R1", baseline, lambda: from_features(baseline, features["validation"]), baseline_details,
               "same exact R0 weights; new validation thresholds only")
    head_models, initial_states = {}, {}
    for config in HEAD_CONFIGS:
        indices = torch.tensor([augmentation * len(train_samples) + index for augmentation in config["augmentations"]
                                for index in range(len(train_samples))])
        rows = [expanded["train"][index] for index in indices.tolist()]
        head, details = train_head(normalized_train[indices], rows, normalized_val, validation, config,
                                   args.output / "history" / f"{config['slot']}.jsonl")
        previous = initial_states.setdefault(config["seed"], details["initialStateFingerprint"])
        if previous != details["initialStateFingerprint"]:
            raise ValueError("Same seed did not produce same head initialization")
        model = core.ImageClassifier(backbone, head, mean.clone(), scale.clone(), 1).eval()
        if state_fingerprint(model.encoder) != encoder_state:
            raise ValueError("Frozen head changed encoder")
        head_models[config["slot"]] = (model, config, indices, rows)
        report.add(config["slot"], model, lambda model=model: from_features(model, features["validation"]), details,
                   "frozen encoder validation feature cache plus trained head")
    head_candidates = [row for row in report.candidates if row["slot"].startswith("H")]
    head_selection = select(head_candidates, [row["slot"] for row in HEAD_CONFIGS])
    save_json(args.output / "head-selection.json", head_selection)
    initial, head_config, indices, rows = head_models[head_selection["reportSlot"]]
    with torch.no_grad():
        epoch_zero = from_features(initial, features["validation"])
        zero_check = compare(from_prefix(initial, prefixes["validation"]), epoch_zero, "cached prefix versus frozen head epoch0")
        image_batch = torch.from_numpy(np.concatenate(validation_inputs[:4], axis=0))
        whole_check = compare(batch_logits(initial, image_batch), torch.cat([initial(value[None]) for value in image_batch]),
                              "whole model batch versus single images")
    targets, mask = core.labels_tensor(rows)
    fixed = coefficients(targets, mask)
    smoke = gradient_smoke(initial, prefixes["train"][indices[:16]], rows[:16], fixed, head_config["loss"], TAIL_CONFIGS[0])
    save_json(args.output / "pre-finetune-checks.json", {"status": "PASS_ACTUAL_TRAIN_VALIDATION_PATHS",
              "epochZero": zero_check, "wholeBatch": whole_check, "gradientSmoke": smoke,
              "normalization": norm_record, "sharedHeadInitializations": initial_states,
              "headInitializationSelection": head_selection, "heldoutInferencePerformed": False})
    tail_seconds = 0.0
    for config in TAIL_CONFIGS:
        model, details = train_tail(initial, prefixes["train"][indices], rows, prefixes["validation"], validation,
                                    config, head_config, epoch_zero, args.output / "history" / f"{config['slot']}.jsonl",
                                    CONFIG["tail"]["combinedHardWallBudgetSeconds"] - tail_seconds)
        tail_seconds += details["elapsedSeconds"]
        details["warmStartModelId"] = head_selection["reportModelId"]
        details["warmStartEligible"] = head_selection["selectionAvailable"]
        if details["bestEpoch"] == 0 and state_fingerprint(model) != state_fingerprint(initial):
            raise ValueError("Restored tail epoch0 differs from initial head")
        if tensor_records({"feature_mean": model.feature_mean, "feature_scale": model.feature_scale}) != norm_record:
            raise ValueError("Tail changed feature normalization")
        report.add(config["slot"], model, lambda model=model: from_prefix(model, prefixes["validation"]), details,
                   "unchanged prefix cache plus candidate tail/head")

    decision = select(report.candidates, ORDER)
    for entry in report.entries:
        entry["metadata"]["selectedByValidation"] = entry["modelId"] == decision["selectedModelId"]
        entry["metadata"]["reportOnly"] = decision["reportOnly"] and entry["modelId"] == decision["reportModelId"]
    _, _, dataset_after = core.read_manifest(args.manifest, {"train", "validation"}, {"train", "validation"})
    if dataset_after != dataset or source_records() != inputs["sourceRecords"]:
        raise ValueError("Source or train/validation images changed during fit")
    preserved = [inputs[key] for key in ["protocol", "parityCriteria", "sourceFreeze", "unitEvidence", "manifest", "trainvalSeal", "preflight"]]
    preserved += inputs["sourceManifests"] + old_sources + [old_selection_record, old_seal_record,
                  baseline_candidate_record, baseline_candidate["checkpoint"], baseline_entry["onnx"]]
    preserved += list(provenance["artifacts"].values()) + [provenance["lockFile"]]
    if cache["reusedTrainingRows"]:
        preserved += [cache["oldCacheReuse"]["cache"], cache["oldCacheReuse"]["evidence"]]
    for item in preserved:
        verify_record(item)
    manifest_path = args.output / "export/manifest.json"
    save_json(manifest_path, {"schemaVersion": 1, "models": report.entries})
    selection_path = args.output / "final-selection.json"
    save_json(selection_path, {"schemaVersion": 1, "status": "FROZEN_BEFORE_HELDOUT_INFERENCE", "frozenAt": now(),
              "startedAt": started_at, **inputs, "dataset": dataset, "config": CONFIG, **decision,
              "baselineSelection": old_selection_record, "headSelection": record(args.output / "head-selection.json"),
              "allModels": report.entries, "selected": [row for row in report.entries if row["modelId"] == decision["selectedModelId"]],
              "reportModel": [row for row in report.entries if row["modelId"] == decision["reportModelId"]],
              "allCheckpoints": [row["checkpoint"] for row in report.candidates],
              "candidateRecords": [record(args.output / "candidates" / f"{row['modelId']}.json") for row in report.candidates],
              "modelManifest": record(manifest_path), "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    seal_path = args.output / "selection-seal.json"
    save_json(seal_path, {"sealedAt": now(), "selection": record(selection_path), "heldoutManifestRead": False,
                        "heldoutInferencePerformed": False, "writePolicy": "exclusive creation; flush and fsync"})
    save_json(args.output / "fit-result.json", {"status": "PASS_V5_FIT_VALIDATION_SELECTION_AND_EXPORT",
              "startedAt": started_at, "finishedAt": now(), "elapsedSeconds": time.perf_counter() - started,
              **decision, "headInitializationSelection": head_selection, "candidates": report.candidates,
              "config": CONFIG, "normalization": norm_record, "combinedTailElapsedSeconds": tail_seconds,
              "cacheEvidence": record(args.output / "cache-evidence.json"), "preFinetuneChecks": record(args.output / "pre-finetune-checks.json"),
              "selectionSeal": record(seal_path), "environment": core.environment(),
              "actualValidationWholeModelForwardCount": sum(row["computeProvenance"]["wholeModelForwardCount"] for row in report.candidates),
              "actualValidationOnnxForwardCount": sum(row["computeProvenance"]["onnxForwardCount"] for row in report.candidates),
              "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    print(f"PASS_V5_FIT_VALIDATION_SELECTION_AND_EXPORT selected={decision['selectedModelId']} report={decision['reportModelId']}", flush=True)


def main():
    args = make_parser().parse_args()
    if not args.output.resolve().is_relative_to((ROOT / ".local/vision-classifiers-v5/training").resolve()):
        raise ValueError("Output must be inside the assigned v5 training directory")
    args.output.mkdir(parents=True, exist_ok=False)
    try:
        fit(args)
    except Exception as error:
        save_json(args.output / "failure.json", {"status": "FAIL_V5_FIT", "failedAt": now(),
                  "error": str(error), "exception": type(error).__name__, "traceback": traceback.format_exc(),
                  "command": [sys.executable, *sys.argv], "heldoutManifestRead": False, "heldoutInferencePerformed": False})
        raise


if __name__ == "__main__":
    main()
