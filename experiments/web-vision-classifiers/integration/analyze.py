"""Recompute quality once per image, resource evidence, native/browser parity.

Only explicit, observed browser result paths are accepted. Timed repetitions
remain performance evidence and never increase the quality denominator.
"""

import argparse
import hashlib
import json
from datetime import datetime, timezone
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[3]
LOCAL = ROOT / ".local/vision-classifiers-v1"
AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
SPLITS = ["evaluation", "external-human", "external-synthetic"]


def record(path):
    return {"path": str(path.resolve()), "bytes": path.stat().st_size,
            "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}


def scores(rows, samples):
    values = {}
    for axis in AXES:
        confusion = {"tp": 0, "tn": 0, "fp": 0, "fn": 0}
        errors, unknown, abstained = [], 0, 0
        for row in rows:
            truth = samples[row["sampleId"]]["labels"][axis]
            prediction = row["observations"][axis]
            if truth == "unknown":
                unknown += 1
                continue
            if prediction == "unknown":
                abstained += 1
            else:
                key = "tp" if truth == "yes" and prediction == "yes" else "fn" if truth == "yes" else "fp" if prediction == "yes" else "tn"
                confusion[key] += 1
            if prediction != truth:
                errors.append({"sampleId": row["sampleId"], "truth": truth, "prediction": prediction})
        n = sum(confusion.values()) + abstained
        correct = confusion["tp"] + confusion["tn"]
        positives, negatives = confusion["tp"] + confusion["fn"], confusion["tn"] + confusion["fp"]
        recall = confusion["tp"] / positives if positives else None
        specificity = confusion["tn"] / negatives if negatives else None
        values[axis] = {"correct": correct, "known": n, "unknownReference": unknown,
                        "abstained": abstained, "accuracy": correct / n if n else None,
                        **confusion, "recall": recall, "specificity": specificity,
                        "balancedAccuracy": (recall + specificity) / 2 if recall is not None and specificity is not None else None,
                        "errors": errors}
    return values


def native_rows(model_id):
    if model_id.startswith("tinyclip"):
        path = LOCAL / f"clip/{model_id}-reference.json"
    elif model_id.startswith("yolo"):
        path = LOCAL / f"web-runner/features-training/reference/{model_id}.json"
    else:
        path = LOCAL / f"training/reference/{model_id}.json"
    reference = json.loads(path.read_text())
    rows = {row["sampleId"]: row for row in reference["rows"]}
    if model_id.endswith("-fp16"):
        parent = json.loads((LOCAL / f"training/reference/{model_id[:-5]}.json").read_text())
        for row in parent["rows"]:
            rows[row["sampleId"]]["inputSha256"] = row["inputSha256"]
    return rows, record(path)


def percentile(values):
    finite = np.asarray([x for x in values if isinstance(x, (int, float)) and np.isfinite(x)])
    return {"count": len(finite), "p50Ms": float(np.percentile(finite, 50)) if len(finite) else None,
            "p95Ms": float(np.percentile(finite, 95)) if len(finite) else None}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-list", type=Path, required=True)
    parser.add_argument("--output", type=Path, default=LOCAL / "analysis/summary.json")
    parser.add_argument("--provider", choices=["wasm", "webgpu"], default="wasm")
    args = parser.parse_args()
    requested = json.loads(args.run_list.read_text())
    dataset = json.loads((LOCAL / "dataset/manifest.json").read_text())
    samples = {sample["sampleId"]: sample for sample in dataset["samples"]}
    expected = {s["sampleId"] for s in dataset["samples"] if s["split"] in SPLITS}
    combined = json.loads((LOCAL / "combined-export/manifest.json").read_text())
    model_entries = {m["modelId"]: m for m in combined["models"]}
    models = []
    for supplied in requested["runs"]:
        path = Path(supplied["path"])
        batch = json.loads(path.read_text())
        model_id = batch["modelId"]
        if batch["source"]["aggregateSha256"] != requested["frozenBrowserSource"] or not batch["sourceUnchanged"]:
            raise ValueError(f"Browser source mismatch: {path}")
        if batch["status"] != "completed" or batch["phase"] != "evaluation" or batch["provider"] != args.provider:
            raise ValueError(f"Not completed {args.provider} quality run: {path}")
        if batch["dataset"]["originalManifest"]["sha256"] != record(LOCAL / "dataset/manifest.json")["sha256"]:
            raise ValueError("Dataset manifest changed")
        if batch["modelManifest"]["originalManifest"]["sha256"] != record(LOCAL / "combined-export/manifest.json")["sha256"]:
            raise ValueError("Combined model manifest changed")
        rows = batch["records"]
        if len(rows) != 84 or {row["sampleId"] for row in rows} != expected:
            raise ValueError(f"Expected 28 unique photos × 3 repeats: {model_id}")
        pairs = {(row["sampleId"], row["repetition"]) for row in rows}
        if len(pairs) != 84 or {row["repetition"] for row in rows} != {1, 2, 3}:
            raise ValueError("Repeated sample/repetition pairs or missing repetitions")
        for row in rows:
            sample = samples[row["sampleId"]]
            if row["runStatus"] != "ok" or row["labels"] != sample["labels"] or row["sampleSha256"] != sample["sha256"]:
                raise ValueError("Image/label/row status differs from sealed dataset")
            if row["modelSha256"] != model_entries[model_id]["onnx"]["sha256"]:
                raise ValueError("Classifier hash changed")
        first = [row for row in rows if row["repetition"] == 1]
        by_sample = {row["sampleId"]: row for row in first}
        stability_changes = sum(row["observations"] != by_sample[row["sampleId"]]["observations"] for row in rows)
        native, ref_record = native_rows(model_id)
        matched_input, mismatched_input, logit_diffs, mismatched_predictions = [], [], [], []
        for row in first:
            ref = native[row["sampleId"]]
            target = matched_input if row["inputSha256"] == ref["inputSha256"] else mismatched_input
            target.append(row["sampleId"])
            expected_predictions = ref.get("predictions", ref.get("observations"))
            if row["observations"] != expected_predictions:
                mismatched_predictions.append({"sampleId": row["sampleId"], "browser": row["observations"], "native": expected_predictions})
            if row["sampleId"] in matched_input:
                expected_logits = ref["logits"] if isinstance(ref["logits"], list) else [ref["logits"][axis] for axis in AXES]
                logit_diffs.append(float(np.max(np.abs(np.array(row["logits"]) - expected_logits))))
        timing = {key: percentile([row["timings"].get(key) for row in rows]) for key in [
            "imageReadVerifyMs", "preprocessMs", "classifierInferenceMs", "yoloInferenceMs", "inferenceMs", "pipelineMs", "endToEndMs", "cleanupMs"]}
        metrics = {split: scores([row for row in first if row["split"] == split], samples) for split in SPLITS}
        assets = batch["preparation"]["assets"]
        model_bytes = sum(asset["bytes"] for asset in assets)
        actual_runtime = batch["actualRuntimeFileBytes"]
        models.append({"modelId": model_id, "run": record(path), "runId": batch["runId"],
            "qualityUniquePhotos": len(first), "timedRuns": len(rows), "metricsBySplit": metrics,
            "timings": timing, "preparation": batch["preparation"]["timings"],
            "assets": assets, "modelBytes": model_bytes, "actualRuntimeFileBytes": actual_runtime,
            "modelPlusRuntimeBytes": model_bytes + actual_runtime,
            "actualRuntimeFiles": batch["actualRuntimeFiles"], "memory": batch["memory"],
            "environment": batch["environment"], "runtime": batch["preparation"]["runtime"],
            "disposal": batch["disposal"], "repetitionPredictionChanges": stability_changes,
            "referenceComparison": {"nativeReference": ref_record, "inputExactMatch": len(matched_input),
                "inputMismatchSampleIds": mismatched_input, "sameInputMaxAbsLogitDifference": max(logit_diffs) if logit_diffs else None,
                "predictionMismatchCount": len(mismatched_predictions), "predictionMismatches": mismatched_predictions},
            "firstRepetitionRows": first})
    result = {"status": "RECOMPUTED_OBSERVED_BROWSER_RUNS", "measuredProvider": args.provider,
        "createdAt": datetime.now(timezone.utc).isoformat(),
        "source": record(Path(__file__)), "runList": record(args.run_list),
        "datasetManifest": record(LOCAL / "dataset/manifest.json"),
        "combinedModelManifest": record(LOCAL / "combined-export/manifest.json"),
        "frozenBrowserSource": requested["frozenBrowserSource"], "models": models,
        "limitations": ["Quality uses first repetition only; 28 distinct images per pipeline",
            "New synthetic16, previous human4, previous synthetic8 reported separately",
            "Memory boundary samples are page/worker estimates, not total OS/GPU/peak RAM",
            "Input mismatches may reflect JPEG browser/native decoding; equal source bytes do not imply equal tensors",
            "Desktop browser only; no actual student tablet/battery/thermal result"]}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    for model in models:
        print(model["modelId"], "bytes", model["modelBytes"], "ms", model["timings"]["inferenceMs"]["p50Ms"])
        for split, axes in model["metricsBySplit"].items():
            print(split, " · ".join(f"{value['correct']}/{value['known']}" for value in axes.values()))
        print("native/browser", model["referenceComparison"])


if __name__ == "__main__":
    main()
