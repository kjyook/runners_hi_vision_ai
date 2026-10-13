"""Post-seal A/B evaluation, fixed v3 D baseline and unchanged diagnostic reuse."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
import traceback
from pathlib import Path

sys.dont_write_bytecode = True
from contract import AXES, MODEL_IDS, SEED, now, record, save_json, verify_record


def verify_selection(directory, expected_sha):
    directory = Path(directory)
    seal_record = record(directory / "selection-seal.json")
    seal = json.loads(Path(seal_record["path"]).read_text())
    verify_record(seal["selection"])
    if seal["selection"]["sha256"] != expected_sha:
        raise ValueError("Selection SHA differs from evaluation GO")
    selection = json.loads(Path(seal["selection"]["path"]).read_text())
    if selection["status"] != "FROZEN_BEFORE_HELDOUT_INFERENCE" or selection["heldoutInferencePerformed"] is not False:
        raise ValueError("A pre-heldout selection is required")
    required = selection["sourceRecords"]["v4"] + selection["sourceRecords"]["readOnlyV2Dependencies"]
    required += selection["allCheckpoints"] + selection["candidateRecords"]
    required += [selection[key] for key in ["protocol", "trainvalSeal", "parityCriteria", "modelManifest", "v3Selection", "v3SelectionSeal"]]
    required += [selection["dataset"]["manifest"]] + [entry["onnx"] for entry in selection["allModels"]]
    required += [{key: item[key] for key in ["path", "bytes", "sha256"]} for item in selection["dataset"]["imageRecords"]]
    for item in required:
        verify_record(item)
    return selection, seal_record


def validate_evaluation(samples, fit_samples, require_counts=True):
    fit_values = {key: {sample.get(key) for sample in fit_samples if sample.get(key)}
                  for key in ["sampleId", "sha256", "groupId", "sourceBoardSha256"]}
    seen, identities = set(), {}
    tests, diagnostics = [], []
    for sample in samples:
        if sample["sampleId"] in seen:
            raise ValueError("Duplicate evaluation ID")
        seen.add(sample["sampleId"])
        role = sample.get("evaluationRole")
        if role not in {"test", "diagnostic"}:
            raise ValueError("Explicit evaluation role required")
        if (sample["split"] == "evaluation") != (role == "test"):
            raise ValueError("New test and diagnostic split mismatch")
        if sample["split"] not in {"evaluation", "external-human", "external-synthetic", "diagnostic-validation"}:
            raise ValueError("Fitting split cannot be evaluated as heldout")
        for key, values in fit_values.items():
            value = sample.get(key)
            if value and value in values:
                raise ValueError(f"Evaluation overlaps fitting {key}")
            if value and identities.setdefault((key, value), role) != role:
                raise ValueError(f"New test overlaps old diagnostic {key}")
        (tests if role == "test" else diagnostics).append(sample)
    counts = {category: sum(sample.get("viewCategory") == category for sample in tests) for category in ["front", "offset", "scale"]}
    families = {sample["groupId"] for sample in tests}
    if require_counts:
        if len(diagnostics) != 156 or len(tests) not in {48, 56, 64, 72} or any(value not in {16, 24} for value in counts.values()) or sum(counts.values()) != len(tests):
            raise ValueError("Expected new48..72 plus diagnostic156 and predeclared view counts")
        if len(families) != len(tests) // 8 or any(sum(sample["groupId"] == group for sample in tests) != 8 for group in families):
            raise ValueError("Expected independent eight-tile test families")
        if sum(sample["split"] == "external-human" for sample in diagnostics) != 4:
            raise ValueError("Expected preserved four real diagnostic images")
    return {"test": len(tests), "diagnostic": len(diagnostics), "testViews": counts, "testFamilies": len(families),
            "fitAndTestDiagnosticIdHashFamilyBoardDisjoint": True}


def paired_changes(left_rows, right_rows):
    left, right = ({row["sampleId"]: row for row in rows} for rows in [left_rows, right_rows])
    if set(left) != set(right):
        raise ValueError("Paired comparison sample IDs differ")
    counts = {axis: dict.fromkeys(["correct_to_wrong", "wrong_to_correct", "both_correct", "both_wrong", "unknown"], 0) for axis in AXES}
    counts_by_role = {}
    rows = []
    for sample_id, first in left.items():
        second = right[sample_id]
        if first["inputSha256"] != second["inputSha256"] or first["groundTruth"] != second["groundTruth"]:
            raise ValueError("Paired comparison input/ground truth differs")
        for axis in AXES:
            truth = first["groundTruth"][axis]
            a, b = first["predictions"][axis], second["predictions"][axis]
            transition = "unknown" if truth == "unknown" else "both_correct" if a == truth and b == truth else "both_wrong" if a != truth and b != truth else "correct_to_wrong" if a == truth else "wrong_to_correct"
            counts[axis][transition] += 1
            role_counts = counts_by_role.setdefault(first.get("evaluationRole", "unspecified"),
                                                    {key: dict.fromkeys(counts[key], 0) for key in AXES})
            role_counts[axis][transition] += 1
            rows.append({"sampleId": sample_id, "axis": axis, "groundTruth": truth, "leftPrediction": a,
                         "rightPrediction": b, "transition": transition, "evaluationRole": first.get("evaluationRole"),
                         "viewCategory": first.get("viewCategory"), "groupId": first["groupId"]})
    return {"leftModelId": left_rows[0]["modelId"], "rightModelId": right_rows[0]["modelId"],
            "uniquePhotos": len(left), "counts": counts, "countsByRole": counts_by_role, "rows": rows}


def summaries(core, logits, samples, thresholds):
    def subset(indices, scope, coverage=False):
        chosen = [samples[index] for index in indices]
        metrics = core.metrics(logits[indices], chosen, thresholds)
        gate = core.validation_gate(metrics)
        gate["split"], gate["scope"] = scope, "Predeclared research assessment; never changes selected model"
        coverage_checks = {}
        if coverage:
            axes = AXES[1:] if scope.startswith("new-test-view") else AXES[2:]
            minimum = 4 if scope.startswith("new-test-view") else 12
            coverage_checks = {f"{axis}.{truth}>={minimum}": sum(sample["labels"][axis] == truth for sample in chosen) >= minimum
                               for axis in axes for truth in ["yes", "no"]}
        gate["coverageChecks"], gate["assessable"] = coverage_checks, all(coverage_checks.values())
        if not gate["assessable"]:
            gate["passed"] = None
        return {"sampleCount": len(chosen), "metrics": metrics, "gate": gate}
    tests = [index for index, sample in enumerate(samples) if sample.get("evaluationRole") == "test"]
    diagnostics = [index for index, sample in enumerate(samples) if sample.get("evaluationRole") == "diagnostic"]
    result = {"newTest": subset(tests, "new-test", True),
              "testByViewCategory": {value: subset([i for i in tests if samples[i].get("viewCategory") == value], "new-test-view-" + value, True)
                                     for value in ["front", "offset", "scale"]},
              "byFamily": {value: subset([i for i, sample in enumerate(samples) if sample["groupId"] == value], "family-" + value)
                           for value in sorted({sample["groupId"] for sample in samples})}}
    if diagnostics:
        result["diagnostics"] = subset(diagnostics, "repeated-diagnostics")
        result["byDiagnosticKind"] = {value: subset([i for i in diagnostics if samples[i].get("diagnosticKind") == value], "diagnostic-" + value)
                                      for value in sorted({samples[i]["diagnosticKind"] for i in diagnostics})}
        result["priorHuman4"] = subset([i for i in diagnostics if samples[i]["split"] == "external-human"], "repeated-real-four")
    return result


def evaluate_model(core, entry, checkpoint_record, samples, output, criteria, context):
    import numpy as np
    import torch

    verify_record(entry["onnx"])
    verify_record(checkpoint_record)
    model_id = entry["modelId"]
    backbone, feature_count, _ = core.encoder("efficientnet_b0")
    model = core.ImageClassifier(backbone, core.make_head(feature_count, SEED), torch.zeros(feature_count), torch.ones(feature_count), 1).eval()
    checkpoint = torch.load(checkpoint_record["path"], map_location="cpu", weights_only=True)
    if checkpoint["modelId"] != model_id or checkpoint["thresholds"] != entry["thresholds"] or checkpoint["axes"] != AXES:
        raise ValueError("Checkpoint metadata differs from model manifest")
    model.load_state_dict(checkpoint["state_dict"], strict=True)
    session = core.session(entry["onnx"]["path"])
    inputs, native, onnx, timings = [], [], [], []
    with torch.inference_mode():
        for sample in samples:
            started = time.perf_counter()
            image = core.image_tensor(sample["path"], 1)
            native_start = time.perf_counter()
            expected = model(image).numpy()[0]
            onnx_start = time.perf_counter()
            actual = session.run(["logits"], {"images": image.numpy()})[0][0]
            finished = time.perf_counter()
            inputs.append(image.numpy())
            native.append(expected)
            onnx.append(actual)
            timings.append({"sampleId": sample["sampleId"], "inputSha256": hashlib.sha256(image.numpy().tobytes()).hexdigest(),
                            "preprocessMs": (native_start - started) * 1000, "pytorchInferenceMs": (onnx_start - native_start) * 1000,
                            "onnxInferenceMs": (finished - onnx_start) * 1000})
    native, onnx = np.stack(native), np.stack(onnx)
    thresholds = np.array([entry["thresholds"][axis] for axis in AXES])
    mismatch = np.any((core.sigmoid(native) >= thresholds) != (core.sigmoid(onnx) >= thresholds), axis=1)
    finite = bool(np.isfinite(native).all() and np.isfinite(onnx).all())
    nonconstant = bool(len(np.unique(native, axis=0)) > 1 and len(np.unique(onnx, axis=0)) > 1)
    passed = finite and nonconstant and not bool(mismatch.any()) and bool(np.allclose(native, onnx, atol=criteria["atol"], rtol=criteria["rtol"]))
    npz_path = output / "reference" / f"{model_id}.npz"
    npz_path.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(npz_path, inputs=np.stack(inputs), logits=native, onnx_logits=onnx,
                        sample_ids=np.array([sample["sampleId"] for sample in samples]))
    rows = core.prediction_rows(native, samples, model_id, entry["thresholds"])
    for index, (row, sample, timing) in enumerate(zip(rows, samples, timings)):
        row["inputSha256"] = timing["inputSha256"]
        row["onnxLogits"] = {axis: float(onnx[index, j]) for j, axis in enumerate(AXES)}
        row["inferenceSource"] = "v4-post-selection-native-and-onnx"
        for key in ["evaluationRole", "diagnosticKind", "viewCategory", "tags", "scenario", "originalV3Split", "originalV3EvaluationRole"]:
            if key in sample:
                row[key] = sample[key]
    json_path = npz_path.with_suffix(".json")
    parity = {"maxAbsLogitError": float(np.max(np.abs(native - onnx))), "predictionMismatches": int(mismatch.sum()),
              "finiteLogits": finite, "nonconstantLogits": nonconstant, "parityPassed": passed}
    save_json(json_path, {"modelId": model_id, "rows": rows, "timingRows": timings, **parity})
    result = {"modelId": model_id, "metrics": summaries(core, native, samples, entry["thresholds"]),
              "thresholds": entry["thresholds"], "model": entry["onnx"], "checkpoint": checkpoint_record,
              "reference": record(npz_path), "referenceJson": record(json_path), "timingRows": timings,
              **parity, "sourceContext": context}
    save_json(output / "models" / f"{model_id}.json", result)
    if not passed:
        raise ValueError(f"Native/ONNX parity failed: {model_id}")
    print(f"EVALUATED {model_id} photos={len(samples)} mismatches=0 maxLogitError={parity['maxAbsLogitError']:.8g}", flush=True)
    return result, rows


def evaluate(args):
    from shared import core
    import numpy as np

    core.set_seed(SEED)
    started, started_at = time.perf_counter(), now()
    selection, selection_seal = verify_selection(args.training_output, args.expected_selection_sha)
    manifest_record = record(args.manifest)
    if manifest_record["sha256"] != args.expected_manifest_sha:
        raise ValueError("Evaluation manifest SHA differs from GO")
    preflight_record = record(args.dataset_preflight)
    if preflight_record["sha256"] != args.expected_preflight_sha or json.loads(args.dataset_preflight.read_text()).get("status") != "PASS":
        raise ValueError("Independent dataset preflight is not the approved PASS record")
    manifest = json.loads(args.manifest.read_text())
    fitting_manifest = json.loads(Path(selection["dataset"]["manifest"]["path"]).read_text())
    design = validate_evaluation(manifest["samples"], fitting_manifest["samples"])
    _, samples, dataset = core.read_manifest(args.manifest, {"evaluation", "external-human", "external-synthetic", "diagnostic-validation"}, {"evaluation", "external-human"})
    old_handover_record = record(args.v3_handover)
    if old_handover_record["sha256"] != args.expected_v3_handover_sha:
        raise ValueError("Original v3 handover SHA differs")
    old_handover = json.loads(args.v3_handover.read_text())
    if old_handover["selection"] != selection["v3Selection"] or old_handover["selectionSeal"] != selection["v3SelectionSeal"]:
        raise ValueError("v3 baseline lineage differs")
    old_selection = json.loads(Path(selection["v3Selection"]["path"]).read_text())
    baseline = next(entry for entry in old_selection["allModels"] if entry["modelId"] == "v3-diverse-eff1")
    baseline_checkpoint = next(item for item in old_selection["allCheckpoints"] if Path(item["path"]).stem == baseline["modelId"])
    old_model = next(item for item in old_handover["models"] if item["modelId"] == baseline["modelId"])
    old_reference = old_model["referenceJson"]
    for item in [old_handover["evaluationResult"], old_handover["evaluationManifest"], old_reference, baseline["onnx"], baseline_checkpoint]:
        verify_record(item)
    old_rows = json.loads(Path(old_reference["path"]).read_text())["rows"]
    evaluator_sources = [record(Path(__file__)), record(Path(__file__).with_name("test_evaluate_contract.py"))]
    save_json(args.output / "evaluation-start.json", {"startedAt": started_at, "command": [sys.executable, *sys.argv],
              "selectionSeal": selection_seal, "evaluationDataset": dataset, "design": design,
              "evaluatorSources": evaluator_sources, "fitSourceRecords": selection["sourceRecords"],
              "evaluationUnitEvidence": record(args.unit_evidence), "v3OriginalHandover": old_handover_record,
              "independentDatasetPreflight": preflight_record,
              "v3OriginalDiagnosticReference": old_reference, "v3NewTestModel": baseline["onnx"],
              "inferencePlan": {"A": len(samples), "B": len(samples), "v3DNewTest": design["test"], "v3DReusedOriginalDiagnostic": 156},
              "retuningPermitted": False, "environmentBefore": core.environment()})
    checkpoints = {Path(item["path"]).stem: item for item in selection["allCheckpoints"]}
    results, rows_by_model = [], {}
    for entry in selection["allModels"]:
        result, rows = evaluate_model(core, entry, checkpoints[entry["modelId"]], samples, args.output, selection["parityPolicy"],
                                      {"kind": "sealed-v4-candidate", "selectionSeal": selection_seal})
        results.append(result)
        rows_by_model[entry["modelId"]] = rows
    tests = [sample for sample in samples if sample["evaluationRole"] == "test"]
    baseline_result, baseline_new_rows = evaluate_model(core, baseline, baseline_checkpoint, tests, args.output, selection["parityPolicy"],
                                                        {"kind": "unchanged-v3-D-new-test-only", "v3Selection": selection["v3Selection"]})
    old_by_id = {row["sampleId"]: row for row in old_rows}
    diagnostics = [sample for sample in samples if sample["evaluationRole"] == "diagnostic"]
    if set(old_by_id) != {sample["sampleId"] for sample in diagnostics}:
        raise ValueError("Old v3 diagnostic identity set changed")
    reused_rows = []
    for sample in diagnostics:
        old = old_by_id[sample["sampleId"]]
        if old["groundTruth"] != sample["labels"] or old["thresholds"] != baseline["thresholds"]:
            raise ValueError("Original v3 diagnostic label/threshold differs")
        row = {**old, "split": sample["split"], "evaluationRole": "diagnostic", "diagnosticKind": sample["diagnosticKind"],
               "originalV3Split": old["split"], "inferenceSource": "immutable-v3-original-diagnostic"}
        reused_rows.append(row)
    baseline_combined = baseline_new_rows + reused_rows
    combined_by_id = {row["sampleId"]: row for row in baseline_combined}
    baseline_combined = [combined_by_id[sample["sampleId"]] for sample in samples]
    rows_by_model[baseline["modelId"]] = baseline_combined
    baseline_combined_path = args.output / "reference" / "v3-diverse-eff1-combined-with-original-diagnostics.json"
    save_json(baseline_combined_path, {"modelId": baseline["modelId"], "rows": baseline_combined,
              "newTestReference": baseline_result["referenceJson"], "originalDiagnostics": old_reference,
              "reusedDiagnosticCount": len(reused_rows), "diagnosticInferenceRerun": False})
    baseline_combined_metrics = summaries(core, np.array([[row["logits"][axis] for axis in AXES] for row in baseline_combined]), samples, baseline["thresholds"])
    pairs = {"A_to_B": paired_changes(rows_by_model[MODEL_IDS["frozen"]], rows_by_model[MODEL_IDS["tail"]]),
             "v3D_to_selected": paired_changes(baseline_combined, rows_by_model[selection["reportModelId"]])}
    pair_path = args.output / "paired-error-transitions.json"
    save_json(pair_path, pairs)
    real_ids = {sample["sampleId"] for sample in samples if sample["split"] == "external-human"}
    real = {model_id: {"rows": [row for row in rows if row["sampleId"] in real_ids],
                       "phoneAllNo": all(row["predictions"]["phone_interaction"] == "no" for row in rows if row["sampleId"] in real_ids),
                       "readingAllNo": all(row["predictions"]["reading_or_writing"] == "no" for row in rows if row["sampleId"] in real_ids)}
            for model_id, rows in rows_by_model.items()}
    real_path = args.output / "repeated-real-four.json"
    save_json(real_path, {"models": real, "pairedAxisTransitions": [row for row in pairs["v3D_to_selected"]["rows"] if row["sampleId"] in real_ids],
              "interpretation": "Repeated diagnostic four, never independent test or threshold selection"})
    _, current_seal = verify_selection(args.training_output, args.expected_selection_sha)
    if current_seal != selection_seal:
        raise ValueError("Selection seal changed during evaluation")
    _, _, current_dataset = core.read_manifest(args.manifest, {"evaluation", "external-human", "external-synthetic", "diagnostic-validation"}, {"evaluation", "external-human"})
    if dataset != current_dataset:
        raise ValueError("Evaluation dataset changed")
    for item in evaluator_sources + [preflight_record, old_handover_record, old_reference, baseline["onnx"], baseline_checkpoint]:
        verify_record(item)
    identical = len({entry["onnx"]["sha256"] for entry in selection["allModels"]}) == 1
    save_json(args.output / "evaluation-result.json", {"status": "PASS_V4_POST_SEAL_NATIVE_ONNX_EVALUATION",
              "startedAt": started_at, "finishedAt": now(), "elapsedSeconds": time.perf_counter() - started,
              "selectionSeal": selection_seal, "selectedModelIdUnchanged": selection["selectedModelId"],
              "AAndBFinalOnnxIdentical": identical, "BImprovementClaimed": False if identical else None,
              "evaluationDataset": dataset, "design": design, "models": results, "baselineNewTest": baseline_result,
              "baselineCombinedMetrics": baseline_combined_metrics, "baselineCombinedReference": record(baseline_combined_path),
              "pairedErrorTransitions": record(pair_path), "repeatedRealFour": record(real_path),
              "originalV3DiagnosticReference": old_reference, "evaluatorSources": evaluator_sources,
              "environment": core.environment(), "retuningPerformed": False,
              "timingScope": "Native sequential CPU inference; browser speed is measured separately"})
    print("PASS_V4_POST_SEAL_NATIVE_ONNX_EVALUATION selection unchanged; A/B final models identical=" + str(identical), flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--training-output", type=Path, required=True)
    parser.add_argument("--expected-selection-sha", required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--expected-manifest-sha", required=True)
    parser.add_argument("--dataset-preflight", type=Path, required=True)
    parser.add_argument("--expected-preflight-sha", required=True)
    parser.add_argument("--v3-handover", type=Path, default=Path(".local/vision-classifiers-v3/training/heldout-handover.json"))
    parser.add_argument("--expected-v3-handover-sha", required=True)
    parser.add_argument("--unit-evidence", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    try:
        evaluate(args)
    except Exception as error:
        save_json(args.output / "failure.json", {"status": "FAIL_V4_EVALUATION", "failedAt": now(), "error": str(error),
                  "exception": type(error).__name__, "traceback": traceback.format_exc(), "command": [sys.executable, *sys.argv]})
        raise


if __name__ == "__main__":
    main()
