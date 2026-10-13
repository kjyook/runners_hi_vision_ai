"""Run the sealed v6 warmstart round on train/new validation; seal before test."""

from __future__ import annotations

import argparse
import copy
import json
import sys
import time
import traceback
from pathlib import Path

sys.dont_write_bytecode = True
from contract import (AXES, CONFIG, DEFINITIONS_SHA, HEAD_CONFIGS, LOCAL, NUMERICAL_SHA,
                      OLD_MANIFEST, OLD_MANIFEST_SHA, OLD_SELECTION, OLD_SELECTION_SHA,
                      ORDER, PARITY, PARITY_SHA, PROTOCOL_SHA, ROOT, TAIL_CONFIGS,
                      now, pinned, record, references_manifest, save_json, source_records,
                      validate_protocol_numbers, validate_trainval, verify_record)


def make_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    for flag in ["manifest", "trainval-seal", "dataset-preflight", "source-freeze"]:
        parser.add_argument("--" + flag, type=Path, required=True)
    for flag in ["manifest", "seal", "preflight", "source-freeze"]:
        parser.add_argument("--expected-" + flag + "-sha", required=True)
    parser.add_argument("--output", type=Path, required=True)
    return parser


def read_inputs(args):
    protocol = pinned(LOCAL / "planning/adopted-protocol.md", PROTOCOL_SHA)
    numerical_record = pinned(LOCAL / "planning/protocol.json", NUMERICAL_SHA)
    definitions_record = pinned(LOCAL / "dataset/boards/generation-v3/definitions.json", DEFINITIONS_SHA)
    parity_record = pinned(LOCAL / "planning/parity-criteria.json", PARITY_SHA)
    numbers = json.loads(Path(numerical_record["path"]).read_text())
    validate_protocol_numbers(numbers)
    parity = json.loads(Path(parity_record["path"]).read_text())
    if any(parity.get(key) != value for key, value in {**PARITY, "protocolSha256": PROTOCOL_SHA}.items()):
        raise ValueError("Parity policy differs")
    sources = source_records()
    freeze_record = pinned(args.source_freeze, args.expected_source_freeze_sha)
    freeze = json.loads(args.source_freeze.read_text())
    if freeze.get("status") != "FROZEN_V6_SOURCE_BEFORE_FIT" or freeze.get("trainingPerformed") is not False:
        raise ValueError("Expected pre-fit source freeze")
    expected = {"sourceRecords": sources, "protocol": protocol, "numericalProtocol": numerical_record,
                "definitions": definitions_record, "parityCriteria": parity_record}
    if any(freeze.get(key) != value for key, value in expected.items()):
        raise ValueError("Prepared source freeze differs")
    verify_record(freeze["unitEvidence"])
    manifest_record = pinned(args.manifest, args.expected_manifest_sha)
    seal_record = pinned(args.trainval_seal, args.expected_seal_sha)
    preflight_record = pinned(args.dataset_preflight, args.expected_preflight_sha)
    preflight = json.loads(args.dataset_preflight.read_text())
    if not str(preflight.get("status", "")).startswith("PASS") or not references_manifest(preflight, manifest_record):
        raise ValueError("Dataset preflight is not PASS for this fitting manifest")
    seal = json.loads(args.trainval_seal.read_text())
    if (seal["protocolSha256"] != PROTOCOL_SHA or seal["manifestSha256"] != manifest_record["sha256"]
            or Path(seal["protocolPath"]).resolve() != Path(protocol["path"])
            or Path(seal["manifestPath"]).resolve() != args.manifest.resolve()):
        raise ValueError("Train/validation seal differs")
    if verify_record(seal["definitions"]) != definitions_record:
        raise ValueError("Train/validation generation definitions differ")
    original_record = pinned(OLD_MANIFEST, OLD_MANIFEST_SHA)
    source_manifests = [verify_record(item) for item in seal["sourceManifests"]]
    if original_record not in source_manifests:
        raise ValueError("Seal must reference the preserved v5 train/validation manifest")
    exclusions = seal.get("excludedIdentities")
    if not isinstance(exclusions, list) or not exclusions or any("labels" in row for row in exclusions):
        raise ValueError("Label-free exclusion identities required")
    if len(exclusions) != 196 or len({row["sampleId"] for row in exclusions}) != 196:
        raise ValueError("Expected 196 unique historical exclusion identities")
    if any(len(row.get("decodedRgbSha256", "")) != 64 for row in exclusions):
        raise ValueError("Excluded identities require decoded RGB SHA without image access")
    forbidden = seal.get("forbiddenGroupIds", [])
    if len(set(forbidden)) != 8:
        raise ValueError("Exactly eight withheld new-test family IDs required")
    original = json.loads(OLD_MANIFEST.read_text())
    manifest = json.loads(args.manifest.read_text())
    design = validate_trainval(manifest, original, exclusions, set(forbidden))
    return {**expected, "parity": parity, "sourceFreeze": freeze_record, "unitEvidence": freeze["unitEvidence"],
            "manifest": manifest_record, "trainvalSeal": seal_record, "preflight": preflight_record,
            "sourceManifests": source_manifests, "design": design}, original, exclusions, numbers


def load_baselines(backbone, provenance, numbers):
    import torch
    from model import load_checkpoint, prefix_snapshot, state_fingerprint, tensor_records
    from shared import core

    selection_record = pinned(OLD_SELECTION, OLD_SELECTION_SHA)
    selection = json.loads(OLD_SELECTION.read_text())
    seal_record = pinned(OLD_SELECTION.parent / "selection-seal.json",
                         "5b9bca504d62f587fcdae54af7a4387c01f166c69663663cfbf274fcda1c3872")
    if json.loads(Path(seal_record["path"]).read_text())["selection"] != selection_record:
        raise ValueError("Original v5 selection seal differs")
    preserved = [selection_record, seal_record]
    for group in selection["sourceRecords"].values():
        preserved.extend(verify_record(item) for item in group)
    baselines = {}
    for key, spec in numbers["preservedBaselines"].items():
        entry = next(row for row in selection["allModels"] if row["modelId"] == spec["modelId"])
        source = next(item for item in selection["candidateRecords"] if Path(item["path"]).stem == spec["modelId"])
        verify_record(source)
        candidate = json.loads(Path(source["path"]).read_text())
        if (candidate["checkpoint"] != spec["checkpoint"] or entry["onnx"] != spec["onnx"]
                or entry["thresholds"] != spec["thresholds"]
                or entry["metadata"]["encoderProvenance"] != provenance):
            raise ValueError("Pinned baseline model/threshold/provenance differs")
        model = core.ImageClassifier(copy.deepcopy(backbone), core.make_head(1280, HEAD_CONFIGS[0]["seed"]),
                                     torch.zeros(1280), torch.ones(1280), 1).eval()
        payload = load_checkpoint(spec["checkpoint"])
        model.load_state_dict(payload["state_dict"], strict=True)
        model.requires_grad_(False)
        if tensor_records({"feature_mean": model.feature_mean, "feature_scale": model.feature_scale}) != spec["normalizationTensorRecords"]:
            raise ValueError("Baseline normalization changed")
        if state_fingerprint(model) != candidate["computeProvenance"]["stateFingerprint"]:
            raise ValueError("Checkpoint state fingerprint differs")
        baselines[key] = (model, entry, candidate)
        preserved.extend([source, verify_record(spec["checkpoint"]), verify_record(spec["onnx"])])
    t1, h2 = baselines["v5T1"][0], baselines["v5H2"][0]
    if state_fingerprint(h2.encoder) != state_fingerprint(backbone):
        raise ValueError("H2 encoder differs from authenticated pretrained cache encoder")
    left, right = prefix_snapshot(t1), prefix_snapshot(h2)
    if left.keys() != right.keys() or not all(torch.equal(left[name], right[name]) for name in left):
        raise ValueError("T1 and H2 cannot share prefix cache")
    if not torch.equal(t1.feature_mean, h2.feature_mean) or not torch.equal(t1.feature_scale, h2.feature_scale):
        raise ValueError("Warmstart normalization not shared")
    return baselines, preserved, {"baselineSelection": selection_record, "baselineSelectionSeal": seal_record,
                                 "equalFrozenPrefixTensorCount": len(left), "equalNormalization": True,
                                 "t1FullPretrainedFeatureCacheUsed": False}


def fit(args):
    import numpy as np
    import torch
    from artifacts import ValidationArtifacts
    from cache import build_cache, decoded_rgb_evidence
    from model import batch_logits, compare, from_features, from_prefix, state_fingerprint, tensor_records
    from objectives import coefficients
    from selection import select
    from shared import core
    from trainers import gradient_smoke, train_head, train_tail

    started_at, started = now(), time.perf_counter()
    inputs, original, exclusions, numbers = read_inputs(args)
    _, samples, dataset = core.read_manifest(args.manifest, {"train", "validation"}, {"train", "validation"})
    if dataset["manifest"] != inputs["manifest"] or any(record(row["path"])["bytes"] != row["bytes"] for row in samples):
        raise ValueError("Fitting manifest/image bytes changed")
    rgb = decoded_rgb_evidence(samples, exclusions)
    save_json(args.output / "decoded-rgb-evidence.json", rgb)
    core.set_seed(HEAD_CONFIGS[0]["seed"])
    backbone, feature_count, provenance = core.encoder("efficientnet_b0")
    if feature_count != 1280:
        raise ValueError("Encoder feature count changed")
    baselines, preserved_baselines, baseline_evidence = load_baselines(backbone, provenance, numbers)
    encoder_state = state_fingerprint(backbone)
    t1, h2 = baselines["v5T1"][0], baselines["v5H2"][0]
    save_json(args.output / "fit-start.json", {"startedAt": started_at, "command": [sys.executable, *sys.argv],
              **inputs, "dataset": dataset, "config": CONFIG, **baseline_evidence,
              "environmentBefore": core.environment(), "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    prefixes, features, expanded, validation_inputs, cache = build_cache(backbone, samples, original, args.output)
    validation = [row for row in samples if row["split"] == "validation"]
    rows = expanded["train"]
    if len(rows) != 1408 or len(validation) != 48:
        raise ValueError("Augmented fitting row count differs")
    mean, scale = h2.feature_mean.detach().clone(), h2.feature_scale.detach().clone()
    norm_record = tensor_records({"feature_mean": mean, "feature_scale": scale})
    normalized_train, normalized_val = (features["train"] - mean) / scale, (features["validation"] - mean) / scale
    report = ValidationArtifacts(args.output, validation, validation_inputs, inputs["parity"], inputs["protocol"], provenance)
    for slot, key, original_threshold in [("R0", "v5T1", True), ("R1", "v5T1", False),
                                          ("R2", "v5H2", True), ("R3", "v5H2", False)]:
        model, entry, candidate = baselines[key]
        details = {"optimizer": None, "epochsRun": 0, "bestEpoch": None, "elapsedSeconds": 0,
                   "sourceCheckpoint": candidate["checkpoint"], "sourceOnnx": entry["onnx"],
                   "weightsUnchanged": True, "trainingPerformed": False,
                   "normalizationUnchanged": True, "thresholdMode": "original" if original_threshold else "new validation calibration"}
        compute = (lambda model=model: from_prefix(model, prefixes["validation"])) if key == "v5T1" else (lambda model=model: from_features(model, features["validation"]))
        report.add(slot, model, compute, details,
                   "shared frozen prefix plus actual v5 T1 tail/head" if key == "v5T1" else "authenticated H2 encoder feature cache plus original H2 head",
                   entry["thresholds"] if original_threshold else None, entry["onnx"] if original_threshold else None)

    head_models, initial_states = {}, {}
    warm_head_state = state_fingerprint(h2.head)
    for config in HEAD_CONFIGS:
        head, details = train_head(h2.head, normalized_train, rows, normalized_val, validation, config,
                                   args.output / "history" / f"{config['slot']}.jsonl")
        if details["initialStateFingerprint"] != warm_head_state or state_fingerprint(h2.head) != warm_head_state:
            raise ValueError("Head did not warmstart from exact immutable H2 state")
        initial_states[config["slot"]] = details["initialStateFingerprint"]
        model = core.ImageClassifier(copy.deepcopy(backbone), head, mean.clone(), scale.clone(), 1).eval()
        if state_fingerprint(model.encoder) != encoder_state:
            raise ValueError("Frozen head changed encoder")
        details["sourceCheckpoint"] = numbers["preservedBaselines"]["v5H2"]["checkpoint"]
        head_models[config["slot"]] = (model, config)
        report.add(config["slot"], model, lambda model=model: from_features(model, features["validation"]), details,
                   "frozen pretrained encoder validation cache plus warmstarted head")

    head_selection = select([row for row in report.candidates if row["slot"].startswith("H")], ["H0", "H1"])
    save_json(args.output / "head-selection.json", head_selection)
    initial, head_config = head_models[head_selection["reportSlot"]]
    with torch.no_grad():
        epoch_zero = from_features(initial, features["validation"])
        zero_check = compare(from_prefix(initial, prefixes["validation"]), epoch_zero, "all validation prefix versus frozen head epoch0")
        image_batch = torch.from_numpy(np.concatenate(validation_inputs[:4], axis=0))
        whole_check = compare(batch_logits(initial, image_batch), torch.cat([initial(value[None]) for value in image_batch]), "whole model batch versus single images")
        h2_zero = compare(from_features(h2, features["validation"]), h2.head(normalized_val), "H2 warmstart fixed normalization parity", 0, 0)
    targets, mask = core.labels_tensor(rows)
    fixed = coefficients(targets, mask)
    before_smoke = state_fingerprint(initial)
    smoke = gradient_smoke(initial, prefixes["train"][:16], rows[:16], fixed, TAIL_CONFIGS[0])
    if state_fingerprint(initial) != before_smoke:
        raise ValueError("Gradient smoke changed actual candidate")
    save_json(args.output / "pre-finetune-checks.json", {"status": "PASS_ACTUAL_TRAIN_VALIDATION_PATHS",
              "epochZero": zero_check, "wholeBatch": whole_check, "warmStartFunction": h2_zero,
              "gradientSmoke": smoke, "normalization": norm_record, "normalizationRecomputed": False,
              "validationWholeModelCheckCounts": {"batchForwardCalls": 1, "imagesInBatch": 4,
                                                   "singleImageForwardCalls": 4, "totalImagePresentations": 8},
              "sharedHeadInitializations": initial_states, "headInitializationSelection": head_selection,
              **baseline_evidence, "heldoutInferencePerformed": False})
    config = TAIL_CONFIGS[0]
    model, details = train_tail(initial, prefixes["train"], rows, prefixes["validation"], validation, config,
                                head_config, epoch_zero, args.output / "history" / "T0.jsonl")
    details["warmStartModelId"] = head_selection["reportModelId"]
    details["warmStartEligible"] = head_selection["selectionAvailable"]
    if details["bestEpoch"] == 0 and state_fingerprint(model) != state_fingerprint(initial):
        raise ValueError("Restored tail epoch0 differs from warmstart head")
    if tensor_records({"feature_mean": model.feature_mean, "feature_scale": model.feature_scale}) != norm_record:
        raise ValueError("Tail changed fixed normalization")
    report.add("T0", model, lambda: from_prefix(model, prefixes["validation"]), details,
               "unchanged prefix cache plus trained candidate tail/head")

    decision = select(report.candidates, ORDER)
    for entry in report.entries:
        entry["metadata"]["selectedByValidation"] = entry["modelId"] == decision["selectedModelId"]
        entry["metadata"]["reportOnly"] = decision["reportOnly"] and entry["modelId"] == decision["reportModelId"]
    _, _, dataset_after = core.read_manifest(args.manifest, {"train", "validation"}, {"train", "validation"})
    if dataset_after != dataset or source_records() != inputs["sourceRecords"]:
        raise ValueError("Source or fitting images changed during fit")
    preserved = [inputs[key] for key in ["protocol", "numericalProtocol", "definitions", "parityCriteria", "sourceFreeze", "unitEvidence", "manifest", "trainvalSeal", "preflight"]]
    preserved += inputs["sourceManifests"] + preserved_baselines + list(provenance["artifacts"].values()) + [provenance["lockFile"]]
    if cache["reusedTrainingRows"]:
        preserved += [cache["oldCacheReuse"]["cache"], cache["oldCacheReuse"]["evidence"]]
    for item in preserved:
        verify_record(item)
    manifest_path = args.output / "export/manifest.json"
    save_json(manifest_path, {"schemaVersion": 1, "models": report.entries})
    selection_path = args.output / "final-selection.json"
    save_json(selection_path, {"schemaVersion": 1, "status": "FROZEN_BEFORE_HELDOUT_INFERENCE", "frozenAt": now(),
              "startedAt": started_at, **inputs, "dataset": dataset, "config": CONFIG, **decision, **baseline_evidence,
              "headSelection": record(args.output / "head-selection.json"), "allModels": report.entries,
              "selected": [row for row in report.entries if row["modelId"] == decision["selectedModelId"]],
              "reportModel": [row for row in report.entries if row["modelId"] == decision["reportModelId"]],
              "allCheckpoints": [row["checkpoint"] for row in report.candidates],
              "candidateRecords": [record(args.output / "candidates" / f"{row['modelId']}.json") for row in report.candidates],
              "modelManifest": record(manifest_path), "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    seal_path = args.output / "selection-seal.json"
    save_json(seal_path, {"sealedAt": now(), "selection": record(selection_path), "heldoutManifestRead": False,
                        "heldoutInferencePerformed": False, "writePolicy": "exclusive creation; flush and fsync"})
    save_json(args.output / "fit-result.json", {"status": "PASS_V6_FIT_VALIDATION_SELECTION_AND_EXPORT",
              "startedAt": started_at, "finishedAt": now(), "elapsedSeconds": time.perf_counter() - started,
              **decision, "headInitializationSelection": head_selection, "candidates": report.candidates,
              "config": CONFIG, "normalization": norm_record, "normalizationRecomputed": False,
              "cacheEvidence": record(args.output / "cache-evidence.json"), "preFinetuneChecks": record(args.output / "pre-finetune-checks.json"),
              "selectionSeal": record(seal_path), "environment": core.environment(),
              "exportedCandidateValidationWholeModelProbeCount": sum(row["computeProvenance"]["wholeModelForwardCount"] for row in report.candidates),
              "preFinetuneValidationWholeModelCheckCounts": {"batchForwardCalls": 1, "imagesInBatch": 4,
                                                            "singleImageForwardCalls": 4, "totalImagePresentations": 8},
              "nativeValidationCountScope": "Exported-candidate single-image probes and pre-finetune batch/single checks reported separately; cache full-encoder probes and prefix/head epoch validation remain in their own evidence, not a global call total",
              "actualValidationOnnxForwardCount": sum(row["computeProvenance"]["onnxForwardCount"] for row in report.candidates),
              "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    print(f"PASS_V6_FIT_VALIDATION_SELECTION_AND_EXPORT selected={decision['selectedModelId']} report={decision['reportModelId']}", flush=True)


def main():
    args = make_parser().parse_args()
    if not args.output.resolve().is_relative_to(LOCAL / "training"):
        raise ValueError("Output must be inside assigned v6 training directory")
    args.output.mkdir(parents=True, exist_ok=False)
    try:
        fit(args)
    except Exception as error:
        save_json(args.output / "failure.json", {"status": "FAIL_V6_FIT", "failedAt": now(),
                  "error": str(error), "exception": type(error).__name__, "traceback": traceback.format_exc(),
                  "command": [sys.executable, *sys.argv], "heldoutManifestRead": False, "heldoutInferencePerformed": False})
        raise


if __name__ == "__main__":
    main()
