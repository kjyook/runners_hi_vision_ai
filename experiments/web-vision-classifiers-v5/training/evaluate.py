"""Post-seal evaluation of the twelve fixed v5 candidates; never performs selection."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
import traceback
from collections import Counter
from pathlib import Path

sys.dont_write_bytecode = True
from contract import (AXES, ORDER, PARITY_SHA, PROTOCOL_SHA, SEEDS, VIEWS, model_id,
                      now, pinned, record, references_manifest, save_json, verify_record)


IDENTITIES = ["sampleId", "sha256", "groupId", "sourceBoardSha256"]
ROLE_SPLITS = {"test": "evaluation", "diagnostic": "external-synthetic"}
# groupSources retains generation provenance, including the old v4 evaluation role.
SOURCE_SPLITS = {"test": {"test", "evaluation"}, "diagnostic": {"evaluation", "external-synthetic"}}


def validate_evaluation(manifest, fitting, require_counts=True):
    """Reject fit/real/old-validation inputs before opening any evaluation pixels."""
    if manifest.get("schemaVersion") != 1 or manifest.get("axes") != AXES:
        raise ValueError("Expected canonical schemaVersion/axes")
    samples = manifest.get("samples", [])
    if not samples:
        raise ValueError("Empty evaluation")
    forbidden = {key: {row[key] for row in fitting if row.get(key)} for key in IDENTITIES}
    seen, owners, families, boards = {}, {}, {}, {}
    counts, views = Counter(), {role: Counter() for role in ROLE_SPLITS}
    for row in samples:
        role = row.get("evaluationRole")
        if role not in ROLE_SPLITS or row.get("split") != ROLE_SPLITS[role]:
            raise ValueError("Only new test and exposed synthetic diagnostic roles are allowed")
        if row.get("viewCategory") not in VIEWS:
            raise ValueError("Expected front/offset/scale view")
        if any(row.get("labels", {}).get(axis) not in {"yes", "no", "unknown"} for axis in AXES):
            raise ValueError("Invalid axis labels")
        for key in IDENTITIES:
            value = row.get(key)
            if not value or value in forbidden[key]:
                raise ValueError(f"Missing or fitting-overlap identity: {key}")
            if owners.setdefault((key, value), role) != role:
                raise ValueError(f"New test crosses exposed diagnostic: {key}")
        for key in ["sampleId", "sha256"]:
            if (key, row[key]) in seen:
                raise ValueError(f"Duplicate evaluation {key}")
            seen[key, row[key]] = True
        group, board = row["groupId"], row["sourceBoardSha256"]
        family_identity = (role, row["viewCategory"], board)
        if families.setdefault(group, family_identity) != family_identity:
            raise ValueError("Family spans roles, views or boards")
        if boards.setdefault(board, group) != group:
            raise ValueError("One source board assigned multiple families")
        counts[role] += 1
        views[role][row["viewCategory"]] += 1
    if require_counts:
        if counts != {"test": 72, "diagnostic": 48}:
            raise ValueError("Expected exactly new72 and exposed synthetic48")
        for role, per_view, per_family in [("test", 24, 12), ("diagnostic", 16, 8)]:
            groups = Counter(row["groupId"] for row in samples if row["evaluationRole"] == role)
            if len(groups) != 6 or set(groups.values()) != {per_family}:
                raise ValueError("Expected six families of the predeclared size per role")
            if dict(views[role]) != dict.fromkeys(VIEWS, per_view):
                raise ValueError("Unexpected view coverage")
    sources = manifest.get("groupSources", [])
    if sources:
        if len(sources) != len(families) or {row["groupId"] for row in sources} != set(families):
            raise ValueError("groupSources must map every family once")
        for source in sources:
            role, view, board = families[source["groupId"]]
            if source["sha256"] != board or source["split"] not in SOURCE_SPLITS[role] or source["viewCategory"] != view:
                raise ValueError("groupSources differs from sample family")
    elif require_counts:
        raise ValueError("groupSources required")
    return {"counts": dict(counts), "views": {key: dict(value) for key, value in views.items()},
            "families": {role: sum(value[0] == role for value in families.values()) for role in ROLE_SPLITS},
            "fitIdFileHashFamilyBoardDisjoint": True, "newAndExposedDisjoint": True,
            "realImagesIncluded": 0, "oldValidationIncluded": 0}


def decoded_inputs(core, samples, fit_rgb_rows):
    """Hash actual decoded RGB and the exact shared FP32 inputs, once per image."""
    import numpy as np
    from PIL import Image, ImageOps

    forbidden = {(tuple(row["shape"]), row["decodedRgbSha256"]) for row in fit_rgb_rows}
    seen, arrays, evidence = set(), [], []
    for row in samples:
        begin = time.perf_counter()
        verify_record({"path": str(Path(row["path"]).resolve()), "sha256": row["sha256"]})
        with Image.open(row["path"]) as source:
            rgb = np.asarray(ImageOps.exif_transpose(source).convert("RGB"), dtype=np.uint8)
        digest = hashlib.sha256(rgb.tobytes()).hexdigest()
        identity = (tuple(rgb.shape), digest)
        if identity in forbidden or identity in seen:
            raise ValueError("Decoded RGB duplicates fitting or another evaluation image")
        if row.get("decodedRgbSha256", digest) != digest:
            raise ValueError("Manifest decoded RGB SHA differs")
        seen.add(identity)
        array = core.image_tensor(row["path"], 1).numpy()
        if array.dtype != np.float32 or array.shape != (1, 3, 224, 224) or not np.isfinite(array).all():
            raise ValueError("Input tensor contract differs")
        arrays.append(array)
        evidence.append({"sampleId": row["sampleId"], "imageSha256": row["sha256"],
                         "shape": list(rgb.shape), "decodedRgbSha256": digest,
                         "inputSha256": hashlib.sha256(array.tobytes()).hexdigest(),
                         "preprocessMs": (time.perf_counter() - begin) * 1000})
    return np.stack(arrays), evidence


def summaries(core, logits, samples, thresholds):
    import numpy as np

    def subset(indices):
        chosen = [samples[i] for i in indices]
        metrics = core.metrics(logits[indices], chosen, thresholds)
        all_no = core.metrics(np.full((len(chosen), 4), -80, dtype=np.float32), chosen, thresholds)
        support = {axis: {"yes": item["tp"] + item["fn"], "no": item["tn"] + item["fp"],
                          "unknown": item["groundTruthUnknown"]} for axis, item in metrics.items()}
        return {"sampleCount": len(chosen), "metrics": metrics, "support": support,
                "allNoBaseline": all_no, "scope": "fixed post-selection assessment; never changes model or thresholds"}
    result = {}
    for role, title in [("test", "newTest"), ("diagnostic", "exposedSynthetic48")]:
        indices = [i for i, sample in enumerate(samples) if sample["evaluationRole"] == role]
        result[title] = subset(indices)
        result[title]["byView"] = {view: subset([i for i in indices if samples[i]["viewCategory"] == view]) for view in VIEWS}
        result[title]["byFamily"] = {
            family: subset([i for i in indices if samples[i]["groupId"] == family])
            for family in sorted({samples[i]["groupId"] for i in indices})}
    return result


def paired_changes(reference_rows, candidate_rows):
    def indexed(rows):
        result = {row["sampleId"]: row for row in rows}
        if not rows or len(result) != len(rows):
            raise ValueError("Empty or duplicate paired rows")
        return result
    left, right = indexed(reference_rows), indexed(candidate_rows)
    if set(left) != set(right):
        raise ValueError("Paired sample sets differ")
    names = ["correct_to_wrong", "wrong_to_correct", "both_correct", "both_wrong", "unknown"]
    counts = {role: {axis: dict.fromkeys(names, 0) for axis in AXES} for role in ROLE_SPLITS}
    changes = []
    for sid, first in left.items():
        second = right[sid]
        if any(first[key] != second[key] for key in ["inputSha256", "groundTruth", "evaluationRole", "groupId"]):
            raise ValueError("Paired input, labels, role or family differ")
        role = first["evaluationRole"]
        for axis in AXES:
            truth, a, b = first["groundTruth"][axis], first["predictions"][axis], second["predictions"][axis]
            transition = ("unknown" if truth == "unknown" else "both_correct" if a == truth and b == truth
                          else "both_wrong" if a != truth and b != truth else "correct_to_wrong" if a == truth else "wrong_to_correct")
            counts[role][axis][transition] += 1
            if transition in {"correct_to_wrong", "wrong_to_correct"}:
                changes.append({"sampleId": sid, "axis": axis, "groundTruth": truth,
                                "referencePrediction": a, "candidatePrediction": b, "transition": transition,
                                "evaluationRole": role, "groupId": first["groupId"], "viewCategory": first["viewCategory"]})
    return {"referenceModelId": reference_rows[0]["modelId"], "candidateModelId": candidate_rows[0]["modelId"],
            "uniquePhotos": len(left), "countsByRole": counts, "changedKnownRows": changes}


def balanced_comparison(candidate, reference):
    """Protocol §6, on the SAME cohort; no pooled-across-cohort improvement claim."""
    if any(candidate[axis]["known"] != reference[axis]["known"]
           or candidate[axis]["groundTruthUnknown"] != reference[axis]["groundTruthUnknown"]
           or candidate[axis]["tp"] + candidate[axis]["fn"] != reference[axis]["tp"] + reference[axis]["fn"] for axis in AXES):
        raise ValueError("Comparison support differs")
    assessable = all(candidate[axis]["balancedAccuracy"] is not None
                     and reference[axis]["balancedAccuracy"] is not None for axis in AXES)
    delta = {}
    for axis in AXES:
        c, r = candidate[axis], reference[axis]
        delta[axis] = {key + "Delta": c[key] - r[key] if c[key] is not None and r[key] is not None else None
                       for key in ["recall", "specificity", "balancedAccuracy", "fp", "fn", "correct"]}
        delta[axis]["recallSpecificityTradeoff"] = (
            delta[axis]["recallDelta"] is not None and delta[axis]["specificityDelta"] is not None
            and delta[axis]["recallDelta"] * delta[axis]["specificityDelta"] < 0)
    pair_delta = sum(delta[axis]["balancedAccuracyDelta"] for axis in AXES[1:3]) / 2 if assessable else None
    checks = {"headPhoneMeanBAStrictlyHigher": pair_delta > 0 if assessable else None,
              **{axis + "BANondecreasing": delta[axis]["balancedAccuracyDelta"] >= 0 if assessable else None for axis in AXES}}
    regression = [axis for axis in AXES if delta[axis]["balancedAccuracyDelta"] is not None and delta[axis]["balancedAccuracyDelta"] < 0]
    tradeoffs = [axis for axis in AXES if delta[axis]["recallSpecificityTradeoff"]]
    return {"assessable": assessable, "balancedImprovement": all(checks.values()) if assessable else None,
            "headPhoneMeanBADelta": pair_delta, "checks": checks, "axes": delta,
            "balancedAccuracyRegressionAxes": regression, "recallSpecificityTradeoffAxes": tradeoffs,
            "interpretation": "unassessable" if not assessable else "balanced_improvement" if all(checks.values())
                              else "tradeoff_or_regression" if regression or tradeoffs else "no_strict_balanced_improvement"}


def native_onnx_parity(core, native, onnx, thresholds, criteria):
    import numpy as np

    if native.shape != onnx.shape or len(native.shape) != 2 or native.shape[1] != 4 or not len(native):
        raise ValueError("Logit shape differs")
    threshold_values = np.array([thresholds[axis] for axis in AXES])
    finite = bool(np.isfinite(native).all() and np.isfinite(onnx).all())
    nonconstant = bool(len(np.unique(native, axis=0)) > 1 and len(np.unique(onnx, axis=0)) > 1)
    differences = (core.sigmoid(native) >= threshold_values) != (core.sigmoid(onnx) >= threshold_values)
    passed = finite and nonconstant and not differences.any() and np.allclose(native, onnx, atol=criteria["atol"], rtol=criteria["rtol"])
    return {"parityPassed": bool(passed), "finiteLogits": finite, "nonconstantLogits": nonconstant,
            "predictionMismatches": int(np.any(differences, axis=1).sum()),
            "axisDecisionMismatches": int(differences.sum()),
            "maxAbsLogitError": float(np.abs(native - onnx).max()) if finite else None}


def verify_selection(directory, expected_sha, expected_seal_sha):
    directory = Path(directory)
    seal_record = pinned(directory / "selection-seal.json", expected_seal_sha)
    seal = json.loads(Path(seal_record["path"]).read_text())
    verify_record(seal["selection"])
    if seal["selection"]["sha256"] != expected_sha:
        raise ValueError("Selection differs from evaluation GO")
    selection = json.loads(Path(seal["selection"]["path"]).read_text())
    if selection["status"] != "FROZEN_BEFORE_HELDOUT_INFERENCE" or selection["heldoutManifestRead"] is not False or selection["heldoutInferencePerformed"] is not False:
        raise ValueError("Expected selection frozen before heldout access")
    if selection["protocol"]["sha256"] != PROTOCOL_SHA or selection["parityCriteria"]["sha256"] != PARITY_SHA:
        raise ValueError("Protocol/parity differs")
    records = [item for group in selection["sourceRecords"].values() for item in group]
    records += selection["allCheckpoints"] + selection["candidateRecords"]
    records += [selection[key] for key in ["protocol", "parityCriteria", "sourceFreeze", "manifest", "trainvalSeal", "modelManifest"]]
    records += [item["onnx"] for item in selection["allModels"]]
    for item in records:
        verify_record(item)
    expected_ids = [model_id(slot) for slot in ORDER]
    if [entry["modelId"] for entry in selection["allModels"]] != expected_ids:
        raise ValueError("The twelve fixed candidates are required")
    if selection["reportModelId"] not in expected_ids or selection["selectedModelId"] not in [None, *expected_ids]:
        raise ValueError("Frozen selected/report candidate missing")
    candidates = [json.loads(Path(item["path"]).read_text()) for item in selection["candidateRecords"]]
    by_id = {row["modelId"]: row for row in candidates}
    if len(by_id) != 12 or set(by_id) != set(expected_ids):
        raise ValueError("Candidate record set differs")
    for entry in selection["allModels"]:
        candidate = by_id[entry["modelId"]]
        if any(candidate[key] != entry[key] for key in ["thresholds", "onnx"]):
            raise ValueError("Frozen candidate threshold/model disagreement")
    return selection, seal_record, by_id


def read_authorized_inputs(args):
    if not args.evaluation_go:
        raise ValueError("Explicit post-selection evaluation GO is required before accessing evaluation data")
    freeze_record = pinned(args.evaluation_source_freeze, args.expected_source_freeze_sha)
    freeze = json.loads(Path(freeze_record["path"]).read_text())
    initial_statuses = {"FROZEN_EVALUATION_SOURCE_BEFORE_TEST_ACCESS", "FROZEN_EVALUATION_SOURCE_BEFORE_INFERENCE"}
    correction = freeze.get("status") == "FROZEN_EVALUATION_SOURCE_CORRECTION_WITHOUT_RESELECTION"
    if not correction and (freeze.get("status") not in initial_statuses or freeze.get("heldoutInferencePerformed") is not False):
        raise ValueError("Evaluation sources were not frozen before inference or an authorized correction")
    if correction:
        if freeze.get("resultBasedChange") is not False or not freeze.get("preservedFailedAttempts"):
            raise ValueError("A post-failure correction requires unchanged selection and preserved failures")
        for item in freeze["preservedFailedAttempts"]:
            verify_record(item)
    source_paths = {Path(item["path"]).resolve() for item in freeze["evaluationSources"]}
    if source_paths != {Path(__file__).resolve(), Path(__file__).with_name("test_evaluate_contract.py").resolve()}:
        raise ValueError("Evaluation source set differs")
    for item in freeze["evaluationSources"] + [freeze["unitEvidence"], freeze["fitDecodedRgb"], freeze["selection"], freeze["selectionSeal"]]:
        verify_record(item)
    if freeze["selection"]["sha256"] != args.expected_selection_sha or freeze["selectionSeal"]["sha256"] != args.expected_selection_seal_sha:
        raise ValueError("Source freeze refers to different selection")
    selection, selection_seal, candidates = verify_selection(args.training_output, args.expected_selection_sha, args.expected_selection_seal_sha)
    if freeze["fitSourceRecords"] != selection["sourceRecords"]:
        raise ValueError("Evaluation freeze and fit sources disagree")
    manifest_record = pinned(args.manifest, args.expected_manifest_sha)
    dataset_seal_record = pinned(args.dataset_seal, args.expected_dataset_seal_sha)
    preflight_record = pinned(args.dataset_preflight, args.expected_preflight_sha)
    seal = json.loads(Path(dataset_seal_record["path"]).read_text())
    preflight = json.loads(Path(preflight_record["path"]).read_text())
    if not str(preflight.get("status", "")).startswith("PASS") or preflight.get("failures") or preflight.get("requiredCorrections"):
        raise ValueError("Independent preflight must be the approved PASS without unresolved failures")
    if not references_manifest(seal, manifest_record) or not references_manifest(preflight, manifest_record):
        raise ValueError("Dataset seal/preflight does not reference this exact manifest")
    manifest = json.loads(Path(manifest_record["path"]).read_text())
    fitting = json.loads(Path(selection["manifest"]["path"]).read_text())["samples"]
    design = validate_evaluation(manifest, fitting)
    fit_rgb = json.loads(Path(freeze["fitDecodedRgb"]["path"]).read_text())["rows"]
    if {row["sampleId"] for row in fit_rgb} != {row["sampleId"] for row in fitting}:
        raise ValueError("Fit RGB evidence identity set differs")
    context = {"evaluationSourceFreeze": freeze_record, "selection": freeze["selection"], "selectionSeal": selection_seal,
               "manifest": manifest_record, "datasetSeal": dataset_seal_record, "datasetPreflight": preflight_record,
               "fitDecodedRgb": freeze["fitDecodedRgb"], "design": design}
    return selection, candidates, manifest, fit_rgb, context


def save_npz(path, **arrays):
    import numpy as np
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("xb") as stream:
        np.savez_compressed(stream, **arrays)
    return record(path)


def reused_computation(cache, actual_fingerprint, onnx_record):
    return cache.get((actual_fingerprint, onnx_record["sha256"]))


def load_checkpoint(checkpoint_record):
    import torch
    # These exact local checkpoints were hashed in the selection seal. Fit metadata
    # contains this torch string subclass; no general pickle execution is enabled.
    verify_record(checkpoint_record)
    with torch.serialization.safe_globals([torch.torch_version.TorchVersion]):
        return torch.load(checkpoint_record["path"], map_location="cpu", weights_only=True)


def evaluate(args):
    started, started_at = time.perf_counter(), now()
    selection, candidates, manifest, fit_rgb, context = read_authorized_inputs(args)
    if args.output.exists():
        raise ValueError("Evaluation output must be new; preserve earlier evidence")
    from shared import core
    from model import state_fingerprint
    import numpy as np
    import torch

    core.set_seed(SEEDS[0])
    samples = manifest["samples"]
    save_json(args.output / "evaluation-start.json", {"startedAt": started_at, "command": [sys.executable, *sys.argv],
              **context, "fitSourceRecords": selection["sourceRecords"], "environmentBefore": core.environment(),
              "selectedModelId": selection["selectedModelId"], "reportModelId": selection["reportModelId"],
              "retuningPermitted": False, "qualityDenominator": "72 new images; exposed48 reported separately",
              "inferencePlan": "12 fixed candidates; native and ONNX reuse only when actual state fingerprint and ONNX bytes both match"})
    args.run_started = True
    for group in manifest["groupSources"]:
        verify_record({"path": str(Path(group["path"]).resolve()), "sha256": group["sha256"]})
    inputs, input_rows = decoded_inputs(core, samples, fit_rgb)
    input_record = save_npz(args.output / "reference/inputs.npz", inputs=inputs, sample_ids=np.array([row["sampleId"] for row in samples]))
    save_json(args.output / "input-evidence.json", {"inputs": input_record, "rows": input_rows,
              "decodedRgbFitAndEvaluationDisjoint": True, "decodedRgbEvaluationUnique": True})
    backbone, feature_count, _ = core.encoder("efficientnet_b0")
    model = core.ImageClassifier(backbone, core.make_head(feature_count, SEEDS[0]), torch.zeros(feature_count), torch.ones(feature_count), 1).eval()
    if sum(value.numel() for value in model.parameters()) != 4172032:
        raise ValueError("Architecture changed")
    cache, results, rows_by_model = {}, [], {}
    for entry in selection["allModels"]:
        mid, thresholds = entry["modelId"], entry["thresholds"]
        candidate = candidates[mid]
        checkpoint = load_checkpoint(candidate["checkpoint"])
        if checkpoint["modelId"] != mid or checkpoint["thresholds"] != thresholds or checkpoint["axes"] != AXES:
            raise ValueError("Checkpoint metadata differs from frozen candidate")
        model.load_state_dict(checkpoint["state_dict"], strict=True)
        model.eval().requires_grad_(False)
        fingerprint = state_fingerprint(model)
        if fingerprint != checkpoint["stateFingerprint"] or fingerprint != candidate["computeProvenance"]["stateFingerprint"]:
            raise ValueError("Actual checkpoint state fingerprint differs")
        key = fingerprint, entry["onnx"]["sha256"]
        previous = reused_computation(cache, fingerprint, entry["onnx"])
        timings = []
        if previous:
            native, onnx = previous["native"], previous["onnx"]
        else:
            session = core.session(entry["onnx"]["path"])
            if [(item.name, item.shape) for item in session.get_inputs()] != [("images", [1, 3, 224, 224])] or [(item.name, item.shape) for item in session.get_outputs()] != [("logits", [1, 4])]:
                raise ValueError("ONNX IO contract differs")
            native_rows, onnx_rows = [], []
            with torch.inference_mode():
                for sample, values, evidence in zip(samples, inputs, input_rows):
                    if hashlib.sha256(values.tobytes()).hexdigest() != evidence["inputSha256"]:
                        raise ValueError("Actual inference input SHA differs")
                    begin = time.perf_counter()
                    expected = model(torch.from_numpy(values)).numpy()[0]
                    middle = time.perf_counter()
                    actual = session.run(["logits"], {"images": values})[0][0]
                    end = time.perf_counter()
                    native_rows.append(expected)
                    onnx_rows.append(actual)
                    timings.append({"sampleId": sample["sampleId"], "inputSha256": evidence["inputSha256"],
                                    "pytorchInferenceMs": (middle - begin) * 1000, "onnxInferenceMs": (end - middle) * 1000})
            native, onnx = np.stack(native_rows), np.stack(onnx_rows)
            del session
        if state_fingerprint(model) != fingerprint:
            raise ValueError("Inference mutated model state")
        parity = native_onnx_parity(core, native, onnx, thresholds, selection["parity"])
        provenance = {"stateFingerprint": fingerprint, "onnxSha256": entry["onnx"]["sha256"],
                      "actualPytorchForwardCount": 0 if previous else len(samples),
                      "actualOnnxForwardCount": 0 if previous else len(samples),
                      "logitsReusedFromModelId": previous["modelId"] if previous else None,
                      "reusedReference": previous["reference"] if previous else None,
                      "reusedReferenceJson": previous["referenceJson"] if previous else None,
                      "reusedCheckpoint": previous["checkpoint"] if previous else None,
                      "sameWeightProof": "actual sorted state tensor bytes/dtypes/shapes/names SHA and identical ONNX file SHA",
                      "decisionsRecomputedAtFrozenThresholds": True, "timingRowsAreActualCallsOnly": True}
        rows = core.prediction_rows(native, samples, mid, thresholds)
        onnx_predictions = core.prediction_rows(onnx, samples, mid, thresholds)
        for i, (row, sample) in enumerate(zip(rows, samples)):
            row.update({"inputSha256": input_rows[i]["inputSha256"], "imageSha256": sample["sha256"],
                        "decodedRgbSha256": input_rows[i]["decodedRgbSha256"], "nativeLogits": native[i].tolist(),
                        "onnxLogits": onnx[i].tolist(), "onnxPredictions": onnx_predictions[i]["predictions"],
                        "inferenceSource": "v5-post-selection-native-and-onnx", "logitsReusedFromModelId": provenance["logitsReusedFromModelId"]})
            row.update({key: sample[key] for key in ["evaluationRole", "viewCategory", "scenario", "sourceBoardSha256"] if key in sample})
        reference = save_npz(args.output / "reference" / f"{mid}.npz", logits=native, onnx_logits=onnx,
                             sample_ids=np.array([row["sampleId"] for row in samples]))
        json_path = args.output / "reference" / f"{mid}.json"
        save_json(json_path, {"modelId": mid, "inputs": input_record, "inputArrayKey": "inputs", "rows": rows,
                  "timingRows": timings, "computeProvenance": provenance, **parity})
        result = {"modelId": mid, "slot": candidate["slot"], "thresholds": thresholds, "model": entry["onnx"],
                  "checkpoint": candidate["checkpoint"], "reference": reference, "referenceJson": record(json_path),
                  "metrics": summaries(core, native, samples, thresholds), "computeProvenance": provenance, **parity}
        save_json(args.output / "models" / f"{mid}.json", result)
        if not parity["parityPassed"]:
            raise ValueError(f"Native/ONNX parity failed: {mid}")
        if not previous:
            cache[key] = {"modelId": mid, "native": native, "onnx": onnx, "reference": reference,
                          "referenceJson": result["referenceJson"], "checkpoint": candidate["checkpoint"]}
        results.append(result)
        rows_by_model[mid] = rows
        print(f"EVALUATED {mid} photos={len(samples)} actual={provenance['actualPytorchForwardCount']} reused={provenance['logitsReusedFromModelId']} mismatches=0", flush=True)
    by_id = {row["modelId"]: row for row in results}
    report_id = selection["reportModelId"]
    comparisons = {}
    for baseline in [model_id("R0"), model_id("R1")]:
        comparisons[baseline] = {"candidateModelId": report_id, "referenceModelId": baseline,
                                 "paired": paired_changes(rows_by_model[baseline], rows_by_model[report_id])}
        for cohort in ["newTest", "exposedSynthetic48"]:
            comparisons[baseline][cohort] = balanced_comparison(by_id[report_id]["metrics"][cohort]["metrics"], by_id[baseline]["metrics"][cohort]["metrics"])
    for item in [context["selection"], context["selectionSeal"], context["manifest"], context["datasetSeal"], context["evaluationSourceFreeze"]]:
        verify_record(item)
    verify_selection(args.training_output, args.expected_selection_sha, args.expected_selection_seal_sha)
    result = {"status": "PASS_V5_FIXED_CANDIDATE_EVALUATION", "startedAt": started_at, "finishedAt": now(),
              "elapsedSeconds": time.perf_counter() - started, **context, "models": results,
              "selectedModelId": selection["selectedModelId"], "reportModelId": report_id, "reportOnly": selection["reportOnly"],
              "comparisons": comparisons, "primaryComparison": {"cohort": "newTest", "referenceModelId": model_id("R0"),
              "candidateModelId": report_id, "balancedImprovement": comparisons[model_id("R0")]["newTest"]["balancedImprovement"] if not selection["reportOnly"] else None},
              "uniqueWeightAndOnnxCount": len(cache), "actualPytorchForwardCount": sum(row["computeProvenance"]["actualPytorchForwardCount"] for row in results),
              "actualOnnxForwardCount": sum(row["computeProvenance"]["actualOnnxForwardCount"] for row in results),
              "inputReference": input_record, "inputEvidence": record(args.output / "input-evidence.json"),
              "selectionAndThresholdsUnchanged": True, "testBasedRankingPerformed": False, "retuningPermitted": False,
              "environmentAfter": core.environment(),
              "limitations": ["72 new synthetic photos / six generated families; family correlation remains", "48 exposed synthetic diagnostics reported separately", "Validation selection used 48 photos / four families and is subject to search bias", "Real students and tablet timing were not evaluated by this native process"]}
    save_json(args.output / "evaluation-result.json", result)
    save_json(args.output / "evaluation-seal.json", {"sealedAt": now(), "result": record(args.output / "evaluation-result.json"),
              "selection": context["selection"], "evaluationSourceFreeze": context["evaluationSourceFreeze"], "retuningPermitted": False})
    print(f"PASS_V5_FIXED_CANDIDATE_EVALUATION selected={selection['selectedModelId']} actualNative={result['actualPytorchForwardCount']}", flush=True)


def parser():
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--evaluation-go", action="store_true", help="Pass only after the parent authorizes the exact sealed dataset")
    for name in ["training-output", "manifest", "dataset-seal", "dataset-preflight", "evaluation-source-freeze", "output"]:
        result.add_argument("--" + name, type=Path, required=True)
    for name in ["selection", "selection-seal", "manifest", "dataset-seal", "preflight", "source-freeze"]:
        result.add_argument("--expected-" + name + "-sha", required=True)
    return result


if __name__ == "__main__":
    arguments = parser().parse_args()
    try:
        evaluate(arguments)
    except Exception as error:
        # Preserve partial output only if this authorized run created its start record.
        if getattr(arguments, "run_started", False) and not (arguments.output / "failure.json").exists():
            save_json(arguments.output / "failure.json", {"failedAt": now(), "error": repr(error), "traceback": traceback.format_exc(),
                      "selectionAndThresholdsMustRemainFrozen": True})
        raise
