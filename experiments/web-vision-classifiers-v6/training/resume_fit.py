"""One new, checkpointed T0 warmstart; preserve run1 and six fixed candidates."""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import shutil
import sys
import time
import traceback
from pathlib import Path

sys.dont_write_bytecode = True

from contract import AXES, CONFIG, ORDER, now, record, save_json, verify_record
from resume_contract import PINS, RESUME, RUN1, read_inputs, resume_source_records
from resume_trainers import StopSignals, UserStop


def make_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fit-go", type=Path, required=True)
    parser.add_argument("--expected-fit-go-sha", required=True)
    parser.add_argument("--source-freeze", type=Path, required=True)
    parser.add_argument("--expected-source-freeze-sha", required=True)
    parser.add_argument("--output", type=Path, required=True)
    return parser


def copy_preserved(item, path):
    verify_record(item)
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(item["path"], "rb") as source, path.open("xb") as destination:
        shutil.copyfileobj(source, destination)
        destination.flush()
        os.fsync(destination.fileno())
    result = record(path)
    if any(result[key] != item[key] for key in ["bytes", "sha256"]):
        raise ValueError("Copied immutable artifact differs")
    return result


def reuse_candidates(report, selection, candidates, output, context):
    for candidate, entry, candidate_record in zip(candidates[:6], selection["allModels"][:6], selection["candidateRecords"][:6]):
        copied, model_entry = copy.deepcopy(candidate), copy.deepcopy(entry)
        copied["checkpoint"] = copy_preserved(candidate["checkpoint"], output / "checkpoints" / Path(candidate["checkpoint"]["path"]).name)
        copied["onnx"] = copy_preserved(candidate["onnx"], output / "export" / Path(candidate["onnx"]["path"]).name)
        reuse = {"candidate": candidate_record, "selection": context["records"]["selection"],
                 "checkpoint": candidate["checkpoint"], "onnx": candidate["onnx"],
                 "sameTrainvalManifest": context["records"]["manifest"], "weightsThresholdsAndValidationUnchanged": True}
        copied["computeProvenance"] = {**candidate["computeProvenance"], "wholeModelForwardCount": 0, "onnxForwardCount": 0,
                                       "priorRunComputeProvenance": candidate["computeProvenance"], "resumedRunReuse": reuse}
        copied["training"]["performedInThisRun"] = False
        copied["resumeReuse"] = reuse
        copied["artifactElapsedSeconds"] = 0
        model_entry["onnx"] = copied["onnx"]
        model_entry["metadata"]["computeProvenance"] = copied["computeProvenance"]
        model_entry["metadata"]["resumeReuse"] = reuse
        report.candidates.append(copied)
        report.entries.append(model_entry)
        save_json(output / "candidates" / f"{candidate['modelId']}.json", copied)
    report.baseline = candidates[0]["metrics"]["pooled"]


def fit(args, stop):
    import numpy as np
    import torch
    from artifacts import ValidationArtifacts
    from model import (batch_logits, compare, from_prefix, load_checkpoint, prefix_snapshot,
                       state_fingerprint, tensor_records)
    from objectives import coefficients, validation_losses
    from resume_cache import authenticate_cache
    from resume_trainers import train_resume_tail
    from selection import select
    from shared import core
    from trainers import gradient_smoke

    started_at, started = now(), time.perf_counter()
    context, original, candidates, config = read_inputs(args)
    records = context["records"]
    stop.guard()
    manifest = Path(records["manifest"]["path"])
    _, samples, dataset = core.read_manifest(manifest, {"train", "validation"}, {"train", "validation"})
    if dataset != original["dataset"] or any(record(row["path"])["bytes"] != row["bytes"] for row in samples):
        raise ValueError("Fitting manifest/images differ from run1")
    if {split: sum(row["split"] == split for row in samples) for split in ["train", "validation"]} != {"train": 352, "validation": 48}:
        raise ValueError("Expected exact train352/validation48")
    seal = json.loads(Path(records["trainvalSeal"]["path"]).read_text())
    core.set_seed(config["seed"])
    backbone, feature_count, provenance = core.encoder("efficientnet_b0")
    if feature_count != 1280 or provenance != original["allModels"][-1]["metadata"]["encoderProvenance"]:
        raise ValueError("Encoder architecture/provenance differs")
    model = core.ImageClassifier(backbone, core.make_head(1280, config["seed"]), torch.zeros(1280), torch.ones(1280), 1).eval()
    prefix = prefix_snapshot(model)
    cache_evidence = json.loads(Path(records["cacheEvidence"]["path"]).read_text())
    if state_fingerprint(model.encoder) != cache_evidence["pinnedEncoderStateFingerprint"]:
        raise ValueError("Cache encoder provenance differs")
    payload = load_checkpoint(records["warmstart"])
    if payload["modelId"] != "v6-t0-eff1" or payload["training"]["bestEpoch"] != 35:
        raise ValueError("Expected run1 T0 best35")
    model.load_state_dict(payload["state_dict"], strict=True)
    model.eval().requires_grad_(False)
    if state_fingerprint(model) != candidates[-1]["computeProvenance"]["stateFingerprint"]:
        raise ValueError("Warmstart state fingerprint differs")
    norm = tensor_records({"feature_mean": model.feature_mean, "feature_scale": model.feature_scale})
    if norm != candidates[-1]["normalizationTensorRecords"]:
        raise ValueError("Warmstart normalization differs")
    if any(not torch.equal(value, prefix_snapshot(model)[name]) for name, value in prefix.items()):
        raise ValueError("Warmstart cannot reuse frozen prefix")
    save_json(args.output / "fit-start.json", {"startedAt": started_at, "command": [sys.executable, *sys.argv],
        **context, "dataset": dataset, "config": config, "warmstartMode": "fresh optimizer/RNG from run1 best35",
        "environmentBefore": core.environment(), "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    prefixes, expanded, validation_inputs, cache = authenticate_cache(model, samples, seal, records, args.output, stop)
    rows, validation = expanded["train"], expanded["validation"]
    with np.load(candidates[-1]["validationReference"]["path"], allow_pickle=False) as archive:
        old_logits = archive["logits"].copy()
        if list(archive["sample_ids"]) != [row["sampleId"] for row in validation]:
            raise ValueError("Run1 validation logit identities differ")
    with torch.no_grad():
        epoch0 = from_prefix(model, prefixes["validation"])
        epoch0_parity = compare(epoch0, torch.from_numpy(old_logits), "run2 epoch0 versus run1 best35 all validation", 1e-6, 1e-6)
        vt, vm = core.labels_tensor(validation)
        epoch0_losses = validation_losses(epoch0, vt, vm, coefficients(vt, vm))
        if abs(epoch0_losses["balancedBCE"] - candidates[-1]["validationLoss"]["balancedBCE"]) > 1e-7:
            raise ValueError("Warmstart epoch0 BCE differs from run1 best35")
        images = torch.from_numpy(np.concatenate(validation_inputs[:4], axis=0))
        whole = compare(batch_logits(model, images), torch.cat([model(value[None]) for value in images]), "warmstart full batch/single")
    target, mask = core.labels_tensor(rows)
    fingerprint = state_fingerprint(model)
    smoke = gradient_smoke(model, prefixes["train"][:16], rows[:16], coefficients(target, mask), config)
    if fingerprint != state_fingerprint(model):
        raise ValueError("Throwaway smoke mutated warmstart")
    save_json(args.output / "pre-finetune-checks.json", {"status": "PASS_RESUME_TRAIN_VALIDATION_PATHS",
        "epoch0VersusRun1Best35": epoch0_parity, "epoch0Losses": epoch0_losses, "wholeBatchSingle": whole,
        "gradientSmoke": smoke, "normalization": norm, "normalizationRecomputed": False,
        "frozenPrefixTensorCount": len(prefix), "validationWholeModelCheckCounts": {"batchCalls": 1, "batchImages": 4, "singleCalls": 4},
        "heldoutInferencePerformed": False})
    report = ValidationArtifacts(args.output, validation, validation_inputs, original["parity"], original["protocol"], provenance)
    reuse_candidates(report, original, candidates, args.output, context)
    stop.guard()
    recovery_context = {"resumeProtocol": context["resumeProtocol"], "sourceFreeze": context["sourceFreeze"],
                        "manifest": records["manifest"], "sourceCheckpoint": records["warmstart"],
                        "config": config, "normalization": norm}
    fitted, details = train_resume_tail(model, prefixes["train"], rows, prefixes["validation"], validation,
                                        config, args.output, recovery_context, stop)
    details.update({"performedInThisRun": True, "sourceCheckpoint": records["warmstart"],
                    "resumeProtocol": context["resumeProtocol"], "parentAuthorization": context["parentAuthorization"],
                    "warmStartModelId": "v6-t0-eff1", "warmStartRun": str(RUN1), "epochZeroParity": epoch0_parity})
    if details["bestEpoch"] == 0 and state_fingerprint(fitted) != fingerprint:
        raise ValueError("Epoch0 fallback differs from preserved best35")
    if tensor_records({"feature_mean": fitted.feature_mean, "feature_scale": fitted.feature_scale}) != norm:
        raise ValueError("Resumed training changed fixed normalization")
    report.add("T0", fitted, lambda: from_prefix(fitted, prefixes["validation"]), details,
               "authenticated run1 frozen prefix plus resumed T0 tail/head",
               original_onnx=candidates[-1]["onnx"] if details["bestEpoch"] == 0 else None)
    decision = select(report.candidates, ORDER)
    for entry in report.entries:
        entry["metadata"].update({"selectedByValidation": entry["modelId"] == decision["selectedModelId"],
            "reportOnly": decision["reportOnly"] and entry["modelId"] == decision["reportModelId"],
            "resumeProtocol": context["resumeProtocol"], "parentAuthorization": context["parentAuthorization"],
            "runDirectory": str(args.output.resolve())})
    for item in records.values():
        verify_record(item)
    if resume_source_records() != context["sourceRecords"]:
        raise ValueError("Sources changed during resumed training")
    _, _, dataset_after = core.read_manifest(manifest, {"train", "validation"}, {"train", "validation"})
    if dataset_after != dataset:
        raise ValueError("Fitting images changed during resumed training")
    manifest_path = args.output / "export/manifest.json"
    save_json(manifest_path, {"schemaVersion": 1, "models": report.entries})
    selected = {key: original[key] for key in ["protocol", "numericalProtocol", "definitions", "parityCriteria", "parity", "design"]}
    selected.update({"schemaVersion": 1, "status": "FROZEN_BEFORE_HELDOUT_INFERENCE", "frozenAt": now(), "startedAt": started_at,
        **context, **decision, "dataset": dataset, "manifest": records["manifest"], "trainvalSeal": records["trainvalSeal"],
        "preflight": records["preflight"], "config": {**CONFIG, "resume": config}, "allModels": report.entries,
        "selected": [row for row in report.entries if row["modelId"] == decision["selectedModelId"]],
        "reportModel": [row for row in report.entries if row["modelId"] == decision["reportModelId"]],
        "allCheckpoints": [row["checkpoint"] for row in report.candidates],
        "candidateRecords": [record(args.output / "candidates" / f"{row['modelId']}.json") for row in report.candidates],
        "modelManifest": record(manifest_path), "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    selection_path = args.output / "final-selection.json"
    save_json(selection_path, selected)
    seal_path = args.output / "selection-seal.json"
    save_json(seal_path, {"sealedAt": now(), "selection": record(selection_path), "resumeProtocol": context["resumeProtocol"],
                         "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    save_json(args.output / "fit-result.json", {"status": "PASS_V6_RESUMED_FIT_VALIDATION_SELECTION_AND_EXPORT",
        "startedAt": started_at, "finishedAt": now(), "elapsedSeconds": time.perf_counter() - started,
        **decision, "candidates": report.candidates, "resumeProtocol": context["resumeProtocol"],
        "sourceRecords": context["sourceRecords"], "selectionSeal": record(seal_path),
        "environment": core.environment(), "normalizationUnchanged": True,
        "actualValidationOnnxForwardCount": sum(row["computeProvenance"]["onnxForwardCount"] for row in report.candidates),
        "exportedCandidateValidationWholeModelProbeCount": sum(row["computeProvenance"]["wholeModelForwardCount"] for row in report.candidates),
        "priorCandidateInferencePerformed": False, "stopSignals": list(stop.events),
        "heldoutManifestRead": False, "heldoutInferencePerformed": False})
    print(f"PASS_V6_RESUMED_FIT selected={decision['selectedModelId']} bestAdditionalEpoch={details['bestEpoch']} reason={details['stopReason']}", flush=True)


def main():
    args = make_parser().parse_args()
    if not args.output.resolve().is_relative_to(RESUME / "training"):
        raise ValueError("Resume output must be within the assigned new training subtree")
    args.output.mkdir(parents=True, exist_ok=False)
    with StopSignals() as stop:
        try:
            fit(args, stop)
        except UserStop:
            save_json(args.output / "stopped-before-training.json", {"status": "USER_STOPPED_BEFORE_UPDATE_LOOP",
                "at": now(), "signals": stop.events, "preservedWarmstart": {"path": str(PINS["warmstart"][0]), "sha256": PINS["warmstart"][1]},
                "newTrainingEpochs": 0, "heldoutInferencePerformed": False})
        except Exception as error:
            save_json(args.output / "failure.json", {"status": "FAIL_V6_RESUMED_FIT", "at": now(),
                "error": str(error), "traceback": traceback.format_exc(), "command": [sys.executable, *sys.argv],
                "recoveryPolicy": "Last complete epoch checkpoint remains immutable; no automatic new run",
                "heldoutManifestRead": False, "heldoutInferencePerformed": False})
            raise


if __name__ == "__main__":
    main()
