"""Copy selected, already frozen exports into one self-contained web manifest."""

import copy
import hashlib
import json
import shutil
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
LOCAL = ROOT / ".local/vision-classifiers-v1"
DEST = LOCAL / "combined-export"


def record(path):
    return {"path": str(path.resolve()), "bytes": path.stat().st_size,
            "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}


def main():
    DEST.mkdir(parents=True, exist_ok=True)
    manifest_path = DEST / "manifest.json"
    if manifest_path.exists():
        raise ValueError("Combined manifest already frozen; use a new version rather than overwrite")
    sources = [LOCAL / "training/export/manifest.json", LOCAL / "clip/export/manifest.json",
               LOCAL / "web-runner/features-training/models.json"]
    entries = []
    for source in sources:
        data = json.loads(source.read_text())
        for candidate in data["models"]:
            if candidate["inputKind"] == "features" and candidate["modelId"] != data["selectedByValidation"]:
                continue
            entry = copy.deepcopy(candidate)
            original = Path(entry["onnx"]["path"])
            actual = record(original)
            if actual != entry["onnx"]:
                raise ValueError(f"Export integrity changed: {entry['modelId']}")
            destination = DEST / original.name
            if destination.exists():
                raise ValueError(f"Destination already exists: {destination}")
            shutil.copyfile(original, destination)
            copied = record(destination)
            if copied["bytes"] != actual["bytes"] or copied["sha256"] != actual["sha256"]:
                raise ValueError("Copy changed contents")
            entry["onnx"] = copied
            entry.setdefault("metadata", {})["originalExport"] = actual
            entries.append(entry)
    if len(entries) != 7 or len({e["modelId"] for e in entries}) != 7:
        raise ValueError(f"Expected seven variants across five candidate pipelines; got {len(entries)}")
    value = {"schemaVersion": 1, "frozenAt": datetime.now(timezone.utc).isoformat(),
             "datasetManifest": record(LOCAL / "dataset/manifest.json"),
             "sourceManifests": [record(path) for path in sources], "models": entries,
             "note": "Two CNN backbones in FP32/FP16, two TinyCLIP modes, one validation-selected YOLO head. No test-driven ensemble."}
    manifest_path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    (LOCAL / "integration").mkdir(exist_ok=True)
    receipt = {"status": "PASS_FROZEN_COMBINATION", "manifest": record(manifest_path),
               "source": record(Path(__file__)), "modelIds": [e["modelId"] for e in entries]}
    (LOCAL / "integration/receipt.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps(receipt, ensure_ascii=False))


if __name__ == "__main__":
    main()
