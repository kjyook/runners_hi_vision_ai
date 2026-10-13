"""Prepare an immutable browser manifest for the validation-selected v3 model."""
from copy import deepcopy
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / ".local/vision-classifiers-v3"
OUT = LOCAL / "integration"


def record(path):
    data = path.read_bytes()
    return {"path": str(path), "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}


def write(name, value):
    path = OUT / name
    with path.open("x") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    return record(path)


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    handover_path = LOCAL / "training/run1-handover.json"
    handover = json.loads(handover_path.read_text())
    selection_path = Path(handover["selection"]["path"])
    assert record(selection_path)["sha256"] == handover["selection"]["sha256"]
    export_path = LOCAL / "training/run1/export/manifest.json"
    export = json.loads(export_path.read_text())
    models = [deepcopy(m) for m in export["models"] if m["modelId"] == handover["selectedModelId"]]
    assert len(models) == 1
    model = models[0]
    assert model["metadata"]["selectedByValidation"] is True
    original_model_path = Path(model["onnx"]["path"])
    assert record(original_model_path)["sha256"] == model["onnx"]["sha256"]
    copied = OUT / "models" / original_model_path.name
    copied.parent.mkdir(exist_ok=True)
    if copied.exists():
        raise FileExistsError(copied)
    shutil.copyfile(original_model_path, copied)
    assert record(copied)["sha256"] == model["onnx"]["sha256"]
    model["onnx"]["path"] = str(copied)
    # Normalize the schema enum while retaining the exact original cohort.
    model["calibration"]["selectionCohort"] = model["calibration"]["split"]
    assert model["calibration"]["selectionCohort"] == "new validation24 only"
    model["calibration"]["split"] = "validation"
    parity_path = LOCAL / "planning/parity-criteria.json"
    parity = json.loads(parity_path.read_text())
    model["parity"] = parity
    model_manifest = write("model-manifest.json", {
        "schemaVersion": 1,
        "models": models,
        "sourceExportManifest": record(export_path),
        "sourceSelection": record(selection_path),
        "sourceSelectionSeal": handover["selectionSeal"],
        "sourceParityCriteria": record(parity_path),
        "normalization": "Only path and calibration schema enum; original weights and thresholds unchanged",
    })
    dataset_path = LOCAL / "dataset/evaluation-and-diagnostics.json"
    dataset = json.loads(dataset_path.read_text())
    assert len(dataset["samples"]) == 156
    assert sum(s.get("evaluationRole") == "test" for s in dataset["samples"]) == 48
    dataset_copy = OUT / "evaluation-and-diagnostics.json"
    with dataset_copy.open("xb") as stream:
        stream.write(dataset_path.read_bytes())
    assert record(dataset_copy)["sha256"] == record(dataset_path)["sha256"]
    plan = {
        "createdAt": datetime.now(timezone.utc).isoformat(),
        "status": "frozen_before_v3_browser_execution",
        "modelManifest": model_manifest,
        "datasetManifest": record(dataset_copy),
        "selection": record(selection_path),
        "parityCriteria": record(parity_path),
        "modelId": model["modelId"],
        "uniquePhotos": 156,
        "newTestPhotos": 48,
        "diagnosticPhotos": 108,
        "repetitions": 3,
        "warmupsPerBatch": 2,
        "batches": [
            {"sequenceIndex": 1, "batchLabel": "v3-selected-wasm", "provider": "wasm", "required": True},
            {"sequenceIndex": 2, "batchLabel": "v3-selected-webgpu", "provider": "webgpu", "required": False},
        ],
        "timingConditions": "No concurrent model training/native inference; one Worker/session; batches sequential",
        "interpretation": "Desktop research, same photos repeated; no tablet or independent-sample claim",
        "cpuDevice": "Apple M5 Pro; physical RAM 24 GiB (sysctl observed)",
        "actualStudentTablet": False,
    }
    plan_record = write("browser-plan.json", plan)
    print(json.dumps({"status": "prepared", "plan": plan_record, "model": model["onnx"], "dataset": record(dataset_copy)}, ensure_ascii=False))


if __name__ == "__main__":
    main()
