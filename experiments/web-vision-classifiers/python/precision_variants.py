"""FP16 file-size variants, with fixed thresholds and all-image native parity."""

import argparse
import copy
import json
import time
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
from onnxconverter_common import float16

from core import AXES, file_record, metrics, prediction_rows, read_manifest, save_json, sigmoid


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, default=Path(".local/vision-classifiers-v1/training"))
    parser.add_argument("--dataset", type=Path, default=Path(".local/vision-classifiers-v1/dataset/manifest.json"))
    args = parser.parse_args()
    _, samples, dataset = read_manifest(args.dataset)
    manifest_path = args.output / "models.json"
    model_manifest = json.loads(manifest_path.read_text())
    originals = [row for row in model_manifest["models"] if row["metadata"].get("selectedForBackboneByValidationLoss") and not row["modelId"].endswith("-fp16")]
    results = []
    for original in originals:
        model_id = original["modelId"] + "-fp16"
        target = args.output / "export" / f"{model_id}.onnx"
        start = time.perf_counter()
        try:
            graph = onnx.load(original["onnx"]["path"])
            graph = float16.convert_float_to_float16(graph, keep_io_types=True)
            onnx.checker.check_model(graph)
            onnx.save(graph, str(target))
            reference = np.load(args.output / "reference" / f"{original['modelId']}.npz")
            inputs, expected = reference["inputs"], reference["logits"]
            if list(reference["sample_ids"]) != [sample["sampleId"] for sample in samples]:
                raise ValueError("Reference sample ordering changed")
            options = ort.SessionOptions()
            options.intra_op_num_threads = 4
            options.inter_op_num_threads = 1
            session = ort.InferenceSession(str(target), sess_options=options, providers=["CPUExecutionProvider"])
            outputs, timing_rows = [], []
            for index, sample in enumerate(samples):
                inference_start = time.perf_counter()
                output = session.run(["logits"], {"images": inputs[index:index + 1]})[0]
                outputs.append(output)
                timing_rows.append({"sampleId": sample["sampleId"], "inferenceMs": (time.perf_counter() - inference_start) * 1000})
            outputs = np.concatenate(outputs)
            if not bool(np.isfinite(outputs).all()):
                raise ValueError("Non-finite FP16 outputs")
            max_error = float(np.max(np.abs(outputs - expected)))
            # This is a measured parity report, not a universal accepted accuracy
            # threshold. Native decisions use precisely the original thresholds.
            thresholds_array = np.array([original["thresholds"][axis] for axis in AXES])
            changed = sigmoid(outputs) >= thresholds_array
            previous = sigmoid(expected) >= thresholds_array
            decision_changes = (changed != previous).sum(0).tolist()
            by_split = {}
            for split in sorted({sample["split"] for sample in samples}):
                indices = [index for index, sample in enumerate(samples) if sample["split"] == split]
                by_split[split] = metrics(outputs[indices], [samples[index] for index in indices], original["thresholds"])
            entry = copy.deepcopy(original)
            entry["modelId"] = model_id
            entry["onnx"] = file_record(target)
            entry["metadata"]["precision"] = "FP16 weights/computation with FP32 inputs/outputs"
            entry["metadata"]["precisionParent"] = original["modelId"]
            entry["metadata"]["selectedForBackboneByValidationLoss"] = False
            entry["metadata"]["webgpuShaderF16CheckRequired"] = True
            entry["calibration"]["precisionVariantThresholds"] = "identical parent FP32 thresholds; no test tuning"
            model_manifest["models"] = [row for row in model_manifest["models"] if row["modelId"] != model_id] + [entry]
            rows = prediction_rows(outputs, samples, model_id, "native-fp16-reference", original["thresholds"])
            save_json(args.output / "reference" / f"{model_id}.json", {"modelId": model_id, "rows": rows, "onnxTimingRows": timing_rows})
            results.append({"modelId": model_id, "status": "NATIVE_EXECUTION_MEASURED", "onnx": file_record(target), "fp32Parent": original["onnx"], "maxAbsLogitErrorFromFp32": max_error, "axisOrder": AXES, "decisionChangesAllSplits": decision_changes, "metricsBySplit": by_split, "elapsedSeconds": time.perf_counter() - start, "browserVerified": False})
            print(f"FP16 {model_id}: {target.stat().st_size} bytes, max error={max_error:.7g}, decision changes={decision_changes}", flush=True)
        except Exception as error:
            results.append({"modelId": model_id, "status": "FAILED_NATIVE_PRECISION_VARIANT", "error": {"type": type(error).__name__, "message": str(error)}, "onnxIfCreated": file_record(target) if target.is_file() else None})
            print(f"FAILED FP16 {model_id}: {error}", flush=True)
    save_json(manifest_path, model_manifest)
    save_json(args.output / "export" / "manifest.json", {"schemaVersion": 1, "models": [entry for entry in model_manifest["models"] if entry["metadata"].get("selectedForBackboneByValidationLoss") or entry["modelId"].endswith("-fp16")]})
    save_json(args.output / "precision-result.json", {"schemaVersion": 1, "dataset": dataset["manifest"], "results": results, "limitations": ["Browser/WASM/WebGPU verification remains separate", "Precision variants keep FP32 parent thresholds", "Decision changes are comparison outcomes, not extra training or tuning"]})


if __name__ == "__main__":
    main()
