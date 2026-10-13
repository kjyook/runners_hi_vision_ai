"""Post-seal native/ONNX evaluation shared by v3 arms and fixed v2 baselines."""

from __future__ import annotations

import hashlib
import json
import time
from pathlib import Path

from contract import ARMS, record, save_json, verify_record


def verify_selection(output):
    output = Path(output)
    seal_path = output / "selection-seal.json"
    seal = json.loads(seal_path.read_text())
    verify_record(seal["selection"])
    selection = json.loads(Path(seal["selection"]["path"]).read_text())
    if selection.get("status") != "FROZEN_BEFORE_HELDOUT_INFERENCE" or selection.get("heldoutInferencePerformed") is not False:
        raise ValueError("A pre-heldout v3 selection seal is required")
    required = selection["sourceRecords"]["v3"] + selection["sourceRecords"]["readOnlyV2Dependencies"]
    required += selection["allCheckpoints"] + selection["candidateRecords"]
    required += [selection["protocol"], selection["parityCriteria"], selection["modelManifest"], selection["v2Selection"], selection["v2SelectionSeal"]]
    for arm in ARMS:
        required.append(selection["datasets"][arm]["manifest"])
        required += [{key: row[key] for key in ["path", "bytes", "sha256"]} for row in selection["datasets"][arm]["imageRecords"]]
    required += [entry["onnx"] for entry in selection["allModels"]]
    for item in required:
        verify_record(item)
    return selection, record(seal_path)


def breakdowns(core, logits, samples, thresholds):
    def subset(predicate):
        indices = [index for index, sample in enumerate(samples) if predicate(sample)]
        return core.metrics(logits[indices], [samples[index] for index in indices], thresholds) if indices else None

    result = {
        "bySplit": {value: subset(lambda sample, value=value: sample["split"] == value) for value in sorted({sample["split"] for sample in samples})},
        "byRole": {value: subset(lambda sample, value=value: sample.get("evaluationRole") == value) for value in sorted({sample.get("evaluationRole", "unspecified") for sample in samples})},
        "byDiagnosticKind": {value: subset(lambda sample, value=value: sample.get("diagnosticKind") == value) for value in sorted({sample["diagnosticKind"] for sample in samples if sample.get("diagnosticKind")})},
        "byFamily": core.group_metrics(logits, samples, thresholds),
        "testByViewCategory": {value: subset(lambda sample, value=value: sample.get("evaluationRole") == "test" and sample.get("viewCategory") == value)
                               for value in ["front", "offset", "scale"]},
        "testNonFront": subset(lambda sample: sample.get("evaluationRole") == "test" and sample.get("viewCategory") in {"offset", "scale"}),
    }
    return result


def evaluate_entries(entries, checkpoint_records, samples, output, criteria, source_context):
    from shared import core
    import numpy as np
    import torch

    by_checkpoint = {Path(item["path"]).stem: item for item in checkpoint_records}
    results = []
    for entry in entries:
        model_id, view_count = entry["modelId"], entry["metadata"]["viewCount"]
        if view_count != 1:
            raise ValueError("v3 uses fixed 1-view models only")
        verify_record(entry["onnx"])
        checkpoint_record = by_checkpoint[model_id]
        verify_record(checkpoint_record)
        backbone, feature_count, _ = core.encoder(entry["metadata"]["architecture"])
        model = core.ImageClassifier(backbone, core.make_head(feature_count, 20261012), torch.zeros(feature_count), torch.ones(feature_count), 1).eval()
        model.load_state_dict(torch.load(checkpoint_record["path"], map_location="cpu", weights_only=False)["state_dict"], strict=True)
        session = core.session(entry["onnx"]["path"])
        inputs, native, onnx, timings = [], [], [], []
        with torch.inference_mode():
            for sample in samples:
                start = time.perf_counter()
                image = core.image_tensor(sample["path"], 1)
                native_start = time.perf_counter()
                expected = model(image).numpy()
                onnx_start = time.perf_counter()
                actual = session.run(["logits"], {"images": image.numpy()})[0]
                finished = time.perf_counter()
                inputs.append(image.numpy())
                native.append(expected[0])
                onnx.append(actual[0])
                timings.append({"sampleId": sample["sampleId"], "inputSha256": hashlib.sha256(image.numpy().tobytes()).hexdigest(),
                                "preprocessMs": (native_start - start) * 1000, "pytorchInferenceMs": (onnx_start - native_start) * 1000,
                                "onnxInferenceMs": (finished - onnx_start) * 1000})
        native, onnx = np.stack(native), np.stack(onnx)
        threshold_values = np.array([entry["thresholds"][axis] for axis in core.AXES])
        mismatches = np.any((core.sigmoid(native) >= threshold_values) != (core.sigmoid(onnx) >= threshold_values), axis=1)
        finite = bool(np.isfinite(native).all() and np.isfinite(onnx).all())
        nonconstant = bool(np.unique(native, axis=0).shape[0] > 1 and np.unique(onnx, axis=0).shape[0] > 1)
        max_error = float(np.max(np.abs(native - onnx)))
        parity = finite and nonconstant and bool(np.allclose(native, onnx, atol=criteria["atol"], rtol=criteria["rtol"])) and not bool(mismatches.any())
        reference_npz = output / "reference" / f"{model_id}.npz"
        reference_npz.parent.mkdir(parents=True, exist_ok=True)
        np.savez_compressed(reference_npz, inputs=np.stack(inputs), logits=native, onnx_logits=onnx,
                            sample_ids=np.array([sample["sampleId"] for sample in samples]))
        rows = core.prediction_rows(native, samples, model_id, entry["thresholds"])
        for row, sample, timing in zip(rows, samples, timings):
            row["inputSha256"] = timing["inputSha256"]
            for key in ["evaluationRole", "diagnosticKind", "viewCategory", "tags", "scenario", "originalSplit"]:
                if key in sample:
                    row[key] = sample[key]
        reference_json = output / "reference" / f"{model_id}.json"
        save_json(reference_json, {"modelId": model_id, "rows": rows, "timingRows": timings,
                                   "maxAbsLogitErrorAllImages": max_error, "predictionMismatches": int(mismatches.sum()),
                                   "finiteLogits": finite, "nonconstantLogits": nonconstant, "parityPassed": parity})
        result = {"modelId": model_id, "metrics": breakdowns(core, native, samples, entry["thresholds"]),
                  "thresholds": entry["thresholds"], "model": entry["onnx"], "checkpoint": checkpoint_record,
                  "reference": record(reference_npz), "referenceJson": record(reference_json), "timingRows": timings,
                  "maxAbsLogitError": max_error, "predictionMismatches": int(mismatches.sum()), "finiteLogits": finite,
                  "nonconstantLogits": nonconstant, "parityPassed": parity, "sourceContext": source_context}
        results.append(result)
        save_json(output / "models" / f"{model_id}.json", result)
        if not parity:
            save_json(output / "failure.json", {"status": "FAIL_NATIVE_ONNX_PARITY", "modelId": model_id, "result": result})
            raise ValueError(f"Native/ONNX parity failed: {model_id}")
        print(f"EVALUATED {model_id}: {len(samples)} images, parity0differences, maxError={max_error:.8g}", flush=True)
    return results
