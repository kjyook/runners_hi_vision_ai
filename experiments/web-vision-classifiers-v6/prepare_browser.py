"""Bind the sealed v6 selection and test96/diagnostic120 to browser staging.

No inference, calibration, model selection, or image transformation occurs here.
The caller must pin the exact selection seal and independently checked dataset.
"""
import argparse
from copy import deepcopy
from datetime import datetime, timezone
import hashlib
import json
import math
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / ".local/vision-classifiers-v6"
PROTOCOL_SHA = "2752c4b8c6cb9a55f94c4d271404293378aa4b19fe34ef94a408abc141e14b8e"
PARITY_SHA = "6fcba5f96f456a18ef28ac3ab491e88cc20db95cc087ee58af0604a91a2e4a9f"
AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def data_record(path, data):
    return {"path": str(Path(path).resolve()), "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}


def record(path):
    return data_record(path, Path(path).read_bytes())


def pinned(path, expected_sha):
    path = Path(path).resolve()
    data = path.read_bytes()
    reference = data_record(path, data)
    require(reference["sha256"] == expected_sha, f"SHA mismatch: {path}")
    return data, reference


def referenced(reference):
    data, actual = pinned(reference["path"], reference["sha256"])
    require(actual["bytes"] == reference["bytes"], f"Byte count mismatch: {reference['path']}")
    return data, actual


def same_file_reference(left, right):
    # Dataset provenance records path/SHA; training provenance additionally records size.
    # Compare the common identity, while retaining any supplied size assertion.
    return (Path(left["path"]).resolve() == Path(right["path"]).resolve()
            and left["sha256"] == right["sha256"]
            and ("bytes" not in right or left["bytes"] == right["bytes"]))


def json_bytes(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode()


def prepare(selection_seal_path, selection_seal_sha, dataset_seal_path, dataset_seal_sha,
            dataset_path, dataset_sha, output, local=LOCAL):
    output, local = Path(output).resolve(), Path(local).resolve()
    protocol_path = local / "planning/adopted-protocol.md"
    _, protocol_ref = pinned(protocol_path, PROTOCOL_SHA)
    parity_bytes, parity_ref = pinned(local / "planning/parity-criteria.json", PARITY_SHA)
    parity = json.loads(parity_bytes)
    require(parity["protocolSha256"] == PROTOCOL_SHA and parity["frozenBeforeEvaluation"] is True,
            "Parity criteria must be frozen under the canonical protocol")
    seal_bytes, seal_ref = pinned(selection_seal_path, selection_seal_sha)
    seal = json.loads(seal_bytes)
    require(seal["heldoutInferencePerformed"] is False and seal["heldoutManifestRead"] is False,
            "Selection seal was not made before heldout access")
    selection_bytes, selection_ref = referenced(seal["selection"])
    selection = json.loads(selection_bytes)
    require(selection["status"] == "FROZEN_BEFORE_HELDOUT_INFERENCE"
            and selection["heldoutInferencePerformed"] is False and selection["heldoutManifestRead"] is False,
            "Selection was not frozen before heldout access")
    require(datetime.fromisoformat(selection["frozenAt"]) <= datetime.fromisoformat(seal["sealedAt"]),
            "Selection seal timestamp predates selection")
    require(selection["protocol"] == protocol_ref and selection["parityCriteria"] == parity_ref,
            "Selection uses a different protocol or parity criterion")
    require(selection["selectionSplit"] == "new v6 validation48 only", "Unexpected selection cohort")
    selected_id, report_id = selection["selectedModelId"], selection["reportModelId"]
    require(bool(selected_id) == selection["selectionAvailable"]
            and selection["reportOnly"] == (selected_id is None)
            and (selected_id is None or selected_id == report_id), "Inconsistent report/selected model")
    export_bytes, export_ref = referenced(selection["modelManifest"])
    export = json.loads(export_bytes)
    require(export["models"] == selection["allModels"], "Export manifest differs from sealed models")
    models = [deepcopy(model) for model in export["models"] if model["modelId"] == report_id]
    require(len(models) == 1 and selection["reportModel"] == models, "Report model differs from sealed selection")
    model = models[0]
    require(model["inputKind"] == "image" and model["inputShape"] == [1, 3, 224, 224]
            and model["outputShape"] == [1, 4] and model["axes"] == AXES
            and model["inputName"] == "images" and model["outputName"] == "logits"
            and model["preprocess"]["views"] == [{"kind": "full"}] and model["abstention"] is None,
            "The frozen one-view four-axis model contract changed")
    require(model["metadata"]["selectionSplit"] == "new v6 validation48 only"
            and model["calibration"]["split"] == "validation", "Model has unsealed selection provenance")
    expected_cohort = ("new v5 validation48 only; original v5 thresholds preserved"
                       if model["metadata"]["slot"] in {"R0", "R2"} else "new v6 validation48 only")
    require(model["calibration"]["selectionCohort"] == expected_cohort, "Calibration provenance changed")
    require(set(model["thresholds"]) == set(AXES)
            and all(math.isfinite(model["thresholds"][axis]) and 0 <= model["thresholds"][axis] <= 1 for axis in AXES),
            "Missing or invalid sealed thresholds")
    require(model["parity"] == parity, "Model parity differs from frozen criteria")
    onnx_bytes, onnx_ref = referenced(model["onnx"])

    dataset_bytes, dataset_ref = pinned(dataset_path, dataset_sha)
    dataset_seal_bytes, dataset_seal_ref = pinned(dataset_seal_path, dataset_seal_sha)
    dataset_seal = json.loads(dataset_seal_bytes)
    require(dataset_seal["manifestSha256"] == dataset_ref["sha256"]
            and Path(dataset_seal["manifestPath"]).resolve() == Path(dataset_ref["path"]), "Dataset seal differs")
    require(dataset_seal["protocolSha256"] == PROTOCOL_SHA
            and Path(dataset_seal["protocolPath"]).resolve() == protocol_path, "Dataset protocol differs")
    require(dataset_seal["counts"] == {"test": 96, "diagnostic": 120} and dataset_seal["realPhotos"] == 0
            and dataset_seal["modelOutputsUsedForLabels"] is False
            and dataset_seal["crossCohortIntersections"] == 0, "Dataset is not the sealed synthetic-only cohort")
    require(any(same_file_reference(selection["manifest"], source) for source in dataset_seal["sourceManifests"])
            and same_file_reference(selection["trainvalSeal"], dataset_seal["trainvalSeal"]),
            "Evaluation is unrelated to fitted data")
    referenced(selection["manifest"])
    referenced(selection["trainvalSeal"])
    dataset = json.loads(dataset_bytes)
    require(dataset["datasetId"] == "study-room-behavior-v6-evaluation-and-diagnostics"
            and dataset["axes"] == AXES, "Unexpected dataset identity or axes")
    rows = dataset["samples"]
    require(len(rows) == 216, "Expected 216 unique photos")
    test = [row for row in rows if row.get("evaluationRole") == "test"]
    diagnostic = [row for row in rows if row.get("evaluationRole") == "diagnostic"]
    require(len(test) == 96 and len(diagnostic) == 120, "Expected new test96 plus diagnostic120")
    require(all(row["split"] == "evaluation" and row["sampleId"].startswith("v6-test-") for row in test)
            and all(row["split"] == "external-synthetic" and ((row["diagnosticKind"] == "prior-v4-test" and row["sampleId"].startswith("v4-test-"))
                         or (row["diagnosticKind"] == "prior-v5-test" and row["sampleId"].startswith("v5-test-"))) for row in diagnostic), "Evaluation roles changed")
    diagnostic_counts = {kind: sum(row["diagnosticKind"] == kind for row in diagnostic)
                         for kind in ["prior-v5-test", "prior-v4-test"]}
    require(diagnostic_counts == {"prior-v5-test": 72, "prior-v4-test": 48}
            and dataset_seal["diagnosticCohortCounts"] == diagnostic_counts, "Diagnostic cohort counts changed")
    for key in ["sampleId", "path", "sha256"]:
        require(len({row[key] for row in rows}) == len(rows), f"Duplicate evaluation {key}")
    for row in rows:
        require(row["humanReviewed"] is False and set(row["labels"]) == set(AXES)
                and all(value in {"yes", "no", "unknown"} for value in row["labels"].values()), "Invalid synthetic label contract")
        referenced({key: row[key] for key in ["path", "bytes", "sha256"]})

    # Compute all destination bytes only after pins and contracts pass. No original is edited.
    copied_onnx = output / "models" / Path(onnx_ref["path"]).name
    model["onnx"]["path"] = str(copied_onnx)
    model_manifest_path = output / "model-manifest.json"
    model_manifest_bytes = json_bytes({
        "schemaVersion": 1, "models": models, "sourceExportManifest": export_ref,
        "sourceSelection": selection_ref, "sourceSelectionSeal": seal_ref,
        "sourceProtocol": protocol_ref, "sourceParityCriteria": parity_ref,
        "selectionAvailable": selection["selectionAvailable"], "reportOnly": selection["reportOnly"],
        "normalization": "Only ONNX path changed; weights, thresholds, calibration and metadata unchanged",
    })
    model_manifest_ref = data_record(model_manifest_path, model_manifest_bytes)
    copied_dataset = output / "evaluation-and-diagnostics.json"
    plan_path = output / "browser-plan.json"
    plan = {
        "createdAt": datetime.now(timezone.utc).isoformat(), "status": "frozen_before_v6_browser_execution",
        "preparer": record(__file__), "protocol": protocol_ref,
        "modelManifest": model_manifest_ref, "datasetManifest": data_record(copied_dataset, dataset_bytes),
        "sourceDatasetManifest": dataset_ref, "sourceDatasetSeal": dataset_seal_ref,
        "selection": selection_ref, "selectionSeal": seal_ref, "parityCriteria": parity_ref,
        "modelId": report_id, "selectedModelId": selected_id,
        "selectionAvailable": selection["selectionAvailable"], "reportOnly": selection["reportOnly"],
        "uniquePhotos": 216, "newTestPhotos": 96, "diagnosticPhotos": 120, "diagnosticCohortCounts": diagnostic_counts, "realPhotos": 0,
        "repetitions": 3, "rowsPerProvider": 648, "warmupsPerBatch": 2,
        "batches": [
            {"sequenceIndex": 1, "batchLabel": "v6-selected-wasm", "provider": "wasm", "required": True},
            {"sequenceIndex": 2, "batchLabel": "v6-selected-webgpu", "provider": "webgpu", "required": True},
        ],
        "timingConditions": "No concurrent model training/native inference; one Worker/session; WASM one thread then WebGPU",
        "interpretation": "Desktop research; test96 and exposed v5 diagnostic72/v4 diagnostic48 separate; repeated photos are not independent samples",
        "actualStudentTablet": False, "inferencePerformedByPreparer": False,
    }
    pending = {copied_onnx: onnx_bytes, model_manifest_path: model_manifest_bytes,
               copied_dataset: dataset_bytes, plan_path: json_bytes(plan)}
    require(not any(path.exists() for path in pending), "Staging output already exists; preserve immutable artifacts")
    for path, data in pending.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("xb") as stream:
            stream.write(data)
    return {"status": "prepared_without_inference", "plan": record(plan_path),
            "model": record(copied_onnx), "dataset": record(copied_dataset)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--selection-seal", type=Path, default=LOCAL / "training/run1/selection-seal.json")
    parser.add_argument("--expected-selection-seal-sha", required=True)
    parser.add_argument("--dataset-seal", type=Path, default=LOCAL / "dataset/dataset-seal.json")
    parser.add_argument("--expected-dataset-seal-sha", required=True)
    parser.add_argument("--dataset-manifest", type=Path, default=LOCAL / "dataset/evaluation-and-diagnostics.json")
    parser.add_argument("--expected-dataset-manifest-sha", required=True)
    parser.add_argument("--output", type=Path, default=LOCAL / "web/staging")
    args = parser.parse_args()
    print(json.dumps(prepare(args.selection_seal, args.expected_selection_seal_sha, args.dataset_seal,
                             args.expected_dataset_seal_sha, args.dataset_manifest, args.expected_dataset_manifest_sha, args.output)))


if __name__ == "__main__":
    main()
