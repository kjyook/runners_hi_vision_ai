"""Read a separate heldout manifest only after verifying an immutable fit seal."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
from pathlib import Path

sys.dont_write_bytecode = True
import numpy as np
import torch

from core import (
    AXES, ImageClassifier, encoder, environment, file_record, group_metrics, image_tensor,
    make_head, metrics, now, prediction_rows, read_manifest, save_json,
    session, set_seed, sigmoid, verify_record,
)


def verify_selection(output):
    seal_path = output / "selection-seal.json"
    seal = json.loads(seal_path.read_text())
    verify_record(seal["selection"])
    selection = json.loads(Path(seal["selection"]["path"]).read_text())
    if selection.get("status") != "FROZEN_BEFORE_HELDOUT_INFERENCE" or selection.get("heldoutInferencePerformed") is not False:
        raise ValueError("Selection is not a pre-heldout seal")
    for record in selection["sourceRecords"] + selection["allCheckpoints"] + selection["candidateRecords"]:
        verify_record(record)
    verify_record(selection["protocol"])
    verify_record(selection["parityCriteria"])
    verify_record(selection["modelManifest"])
    verify_record(selection["dataset"]["manifest"])
    for record in selection["dataset"]["imageRecords"]:
        verify_record({key: record[key] for key in ["path", "bytes", "sha256"]})
    for entry in selection["allModels"]:
        verify_record(entry["onnx"])
    return selection, file_record(seal_path)


def assert_holdout_disjoint(samples, evidence, selection):
    fit_ids = {record["sampleId"] for record in selection["dataset"]["imageRecords"]}
    fit_groups = set(selection["dataset"]["groupSplits"])
    fit_hashes = {record["sha256"] for record in selection["dataset"]["imageRecords"]}
    for sample, record in zip(samples, evidence["imageRecords"]):
        if sample["split"] in {"train", "validation"} or sample["sampleId"] in fit_ids or sample["groupId"] in fit_groups or record["sha256"] in fit_hashes:
            raise ValueError(f"Heldout overlaps fitting data: {sample['sampleId']}")


def evaluate(args):
    started_at = now()
    set_seed(20261012)
    selection, seal_record = verify_selection(args.training_output)
    if selection.get("additionalFineTuningNeeded"):
        raise ValueError("Frozen candidates did not pass validation; complete the declared additional training phase before heldout evaluation")
    # Only after the checks above do we read either the heldout manifest or pixels.
    if args.output.exists():
        raise ValueError("Evaluation output already exists; retain it and use a new directory")
    _, samples, evidence = read_manifest(args.manifest, {"evaluation", "external-human", "external-synthetic"})
    if args.expected_manifest_sha and evidence["manifest"]["sha256"] != args.expected_manifest_sha:
        raise ValueError("Heldout manifest SHA differs")
    assert_holdout_disjoint(samples, evidence, selection)
    args.output.mkdir(parents=True)
    save_json(args.output / "evaluation-start.json", {"startedAt": started_at, "selectionVerifiedAt": now(),
                                                    "selectionSeal": seal_record, "heldoutDataset": evidence,
                                                    "sourceOfModelSelection": "Already sealed validation-only selection", "selectedModelId": selection["selectedModelId"]}, exclusive=True)
    checkpoint_by_id = {Path(record["path"]).stem: record for record in selection["allCheckpoints"]}
    results = []
    for entry in selection["allModels"]:
        model_id, view_count = entry["modelId"], entry["metadata"]["viewCount"]
        backbone, feature_count, _ = encoder(entry["metadata"]["architecture"])
        checkpoint = torch.load(checkpoint_by_id[model_id]["path"], map_location="cpu", weights_only=False)
        model = ImageClassifier(backbone, make_head(feature_count * view_count, 20261012), torch.zeros(feature_count * view_count), torch.ones(feature_count * view_count), view_count).eval()
        model.load_state_dict(checkpoint["state_dict"], strict=True)
        runtime = session(entry["onnx"]["path"])
        inputs, native_logits, onnx_logits, timings = [], [], [], []
        with torch.inference_mode():
            for sample in samples:
                start = time.perf_counter()
                images = image_tensor(sample["path"], view_count)
                native_start = time.perf_counter()
                native_output = model(images).numpy()
                onnx_start = time.perf_counter()
                onnx_output = runtime.run(["logits"], {"images": images.numpy()})[0]
                end = time.perf_counter()
                if list(native_output.shape) != [1, 4] or list(onnx_output.shape) != [1, 4]:
                    raise ValueError("Unexpected output shape")
                inputs.append(images.numpy())
                native_logits.append(native_output[0])
                onnx_logits.append(onnx_output[0])
                timings.append({"sampleId": sample["sampleId"], "inputSha256": hashlib.sha256(images.numpy().tobytes()).hexdigest(),
                                "preprocessMs": (native_start - start) * 1000, "pytorchInferenceMs": (onnx_start - native_start) * 1000,
                                "onnxInferenceMs": (end - onnx_start) * 1000})
        native_logits, onnx_logits = np.stack(native_logits), np.stack(onnx_logits)
        threshold_array = np.array([entry["thresholds"][axis] for axis in AXES])
        mismatches = np.any((sigmoid(native_logits) >= threshold_array) != (sigmoid(onnx_logits) >= threshold_array), axis=1)
        difference = float(np.max(np.abs(native_logits - onnx_logits)))
        criteria = selection["parityPolicy"]
        finite = bool(np.isfinite(native_logits).all() and np.isfinite(onnx_logits).all())
        nonconstant = len(samples) > 1 and bool(np.unique(native_logits, axis=0).shape[0] > 1 and np.unique(onnx_logits, axis=0).shape[0] > 1)
        parity_passed = finite and nonconstant and np.allclose(native_logits, onnx_logits, atol=criteria["atol"], rtol=criteria["rtol"]) and not mismatches.any()
        reference_path = args.output / "reference" / f"{model_id}.npz"
        reference_path.parent.mkdir(parents=True, exist_ok=True)
        np.savez_compressed(reference_path, inputs=np.stack(inputs), logits=native_logits, onnx_logits=onnx_logits,
                            sample_ids=np.array([sample["sampleId"] for sample in samples]))
        rows = prediction_rows(native_logits, samples, model_id, entry["thresholds"])
        for row, timing in zip(rows, timings):
            row["inputSha256"] = timing["inputSha256"]
        reference_json = args.output / "reference" / f"{model_id}.json"
        save_json(reference_json, {"modelId": model_id, "rows": rows, "sampleIds": [s["sampleId"] for s in samples],
                                   "timingRows": timings, "maxAbsLogitErrorAllImages": difference, "predictionMismatches": int(mismatches.sum()),
                                   "finiteLogits": finite, "nonconstantLogits": nonconstant, "parityPassed": bool(parity_passed),
                                   "parityCriteria": selection["parityCriteria"]})
        split_metrics = {}
        for split in sorted({sample["split"] for sample in samples}):
            indices = [index for index, sample in enumerate(samples) if sample["split"] == split]
            split_metrics[split] = metrics(native_logits[indices], [samples[index] for index in indices], entry["thresholds"])
        results.append({"modelId": model_id, "metrics": split_metrics, "groupMetrics": group_metrics(native_logits, samples, entry["thresholds"]), "maxAbsLogitError": difference,
                        "predictionMismatches": int(mismatches.sum()), "finiteLogits": finite, "nonconstantLogits": nonconstant,
                        "parityPassed": bool(parity_passed), "reference": file_record(reference_path),
                        "referenceJson": file_record(reference_json), "timingRows": timings})
        save_json(args.output / "evaluation-progress.json", {"status": "EVALUATING", "completed": [result["modelId"] for result in results]})
        if not parity_passed:
            save_json(args.output / "failure.json", {"status": "FAIL_NATIVE_ONNX_PARITY", "modelId": model_id, "modelResult": results[-1], "selectionSeal": seal_record})
            raise ValueError(f"Native ONNX parity failure {model_id}: {difference}")
        print(f"EVALUATED {model_id}: samples={len(samples)}, native/ONNX maxAbsLogitError={difference:.8g}", flush=True)
    verify_selection(args.training_output)
    verify_record(seal_record)
    _, _, final_evidence = read_manifest(args.manifest, {"evaluation", "external-human", "external-synthetic"})
    if evidence != final_evidence:
        raise ValueError("Heldout dataset changed during evaluation")
    save_json(args.output / "evaluation-result.json", {"status": "PASS_POST_SEAL_HELDOUT_NATIVE_ONNX_EVALUATION", "startedAt": started_at,
                                                      "finishedAt": now(), "selectedModelId": selection["selectedModelId"], "selectionSeal": seal_record,
                                                      "heldoutDataset": evidence, "models": results, "environment": environment(),
                                                      "selectionUnchanged": True, "heldoutNotUsedForSelection": True,
                                                      "limitations": ["Synthetic and external holdouts reported separately", "CPU native timing is not tablet/browser timing", "No threshold or model tuning is performed here"]}, exclusive=True)
    print("PASS_POST_SEAL_HELDOUT_NATIVE_ONNX_EVALUATION", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--training-output", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--expected-manifest-sha")
    parser.add_argument("--output", type=Path, required=True)
    evaluate(parser.parse_args())


if __name__ == "__main__":
    main()
