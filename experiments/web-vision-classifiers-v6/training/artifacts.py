"""Validation-only native/ONNX evidence and explicit identical-weight reuse."""

import copy
import hashlib
import shutil
import time

import numpy as np
import torch

from contract import AXES, CONFIG, model_id, now, record, save_json
from model import compare, state_fingerprint, tensor_records
from objectives import coefficients, validation_losses
from selection import choose_thresholds, eligibility, measure
from shared import core


class ValidationArtifacts:
    def __init__(self, output, samples, inputs, parity, protocol, provenance):
        self.output, self.samples, self.inputs = output, samples, inputs
        self.parity, self.protocol, self.provenance = parity, protocol, provenance
        self.targets, self.mask = core.labels_tensor(samples)
        self.fixed = coefficients(self.targets, self.mask)
        self.baseline, self.native_cache, self.candidates, self.entries = None, {}, [], []
        self.input_shas = [hashlib.sha256(value.tobytes()).hexdigest() for value in inputs]
        path = output / "validation/inputs.npz"
        path.parent.mkdir(parents=True, exist_ok=True)
        np.savez_compressed(path, inputs=inputs, sample_ids=np.array([row["sampleId"] for row in samples]))
        self.input_record = record(path)

    def add(self, slot, model, compute_logits, training, native_path, fixed_thresholds=None, original_onnx=None):
        begin = time.perf_counter()
        model.eval()
        fingerprint = state_fingerprint(model)
        mid = model_id(slot)
        previous = self.native_cache.get(fingerprint)
        if previous:
            native = previous["native"]
            whole_checks = []
        else:
            with torch.no_grad():
                native = compute_logits().detach().cpu().numpy()
                whole_checks = [{"sampleId": self.samples[index]["sampleId"],
                                 **compare(model(torch.from_numpy(self.inputs[index])), torch.from_numpy(native[index:index + 1]),
                                           "whole image model versus cached native validation")}
                                for index in sorted({0, len(self.samples) // 2, len(self.samples) - 1})]
        losses = validation_losses(torch.from_numpy(native), self.targets, self.mask, self.fixed)
        if fixed_thresholds is None:
            thresholds, calibration = choose_thresholds(native, self.samples)
        else:
            thresholds = copy.deepcopy(fixed_thresholds)
            calibration = {axis: {"twoClasses": bool(self.fixed["positives"][index] > 0 and self.fixed["negatives"][index] > 0),
                                  "eligibleGridFound": True, "selectedThreshold": thresholds[axis],
                                  "reason": f"{slot} original v5 threshold; no v6 calibration"} for index, axis in enumerate(AXES)}
        metrics = measure(native, self.samples, thresholds)
        if slot == "R0":
            self.baseline = metrics["pooled"]
        if self.baseline is None:
            raise ValueError("R0 must be evaluated before other validation candidates")
        gate = eligibility(metrics, self.baseline, calibration)
        total = sum(value.numel() for value in model.parameters())
        head_count = sum(value.numel() for value in model.head.parameters())
        if total != 4172032 or head_count != 164484:
            raise ValueError("Model architecture/parameter count changed")
        checkpoint = self.output / "checkpoints" / f"{mid}.pt"
        checkpoint.parent.mkdir(parents=True, exist_ok=True)
        torch.save({"modelId": mid, "slot": slot, "architecture": "efficientnet_b0", "viewCount": 1,
                    "featureCount": 1280, "state_dict": model.state_dict(), "thresholds": thresholds,
                    "axes": AXES, "encoderProvenance": self.provenance, "stateFingerprint": fingerprint,
                    "config": CONFIG, "training": training}, checkpoint)
        onnx_path = self.output / "export" / f"{mid}.onnx"
        onnx_path.parent.mkdir(parents=True, exist_ok=True)
        if previous or original_onnx:
            source = previous["onnx"]["path"] if previous else original_onnx["path"]
            shutil.copyfile(source, onnx_path)
            exported = record(onnx_path)
            expected_sha = previous["onnx"]["sha256"] if previous else original_onnx["sha256"]
            if exported["sha256"] != expected_sha:
                raise ValueError("Reused ONNX bytes differ from their source")
        else:
            exported = core.export_onnx(model, onnx_path, torch.from_numpy(self.inputs[0]))
        if previous:
            onnx_logits = previous["onnx_logits"]
        else:
            session = core.session(onnx_path)
            onnx_logits = np.stack([session.run(["logits"], {"images": value})[0][0] for value in self.inputs])
        threshold_values = np.array([thresholds[axis] for axis in AXES])
        mismatches = int(np.any((core.sigmoid(native) >= threshold_values) != (core.sigmoid(onnx_logits) >= threshold_values), axis=1).sum())
        finite = bool(np.isfinite(native).all() and np.isfinite(onnx_logits).all())
        nonconstant = bool(len(np.unique(native, axis=0)) > 1 and len(np.unique(onnx_logits, axis=0)) > 1)
        passed = finite and nonconstant and not mismatches and bool(np.all(np.abs(native - onnx_logits) <= self.parity["atol"] + self.parity["rtol"] * np.abs(native)))
        if not passed or fingerprint != state_fingerprint(model):
            raise ValueError(f"Validation/native/export parity or model mutation failed: {mid}")
        reference = self.output / "validation" / f"{mid}.npz"
        np.savez_compressed(reference, logits=native, onnx_logits=onnx_logits,
                            sample_ids=np.array([row["sampleId"] for row in self.samples]))
        reuse = {"stateFingerprint": fingerprint, "nativeValidationPath": native_path,
                 "nativeLogitsReusedFrom": previous["modelId"] if previous else None,
                 "onnxLogitsReusedFrom": previous["modelId"] if previous else None,
                 "originalOnnxCopied": original_onnx if original_onnx and not previous else None,
                 "wholeModelForwardCount": len(whole_checks), "onnxForwardCount": 0 if previous else len(self.samples),
                 "sameWeightsAllowDifferentThresholds": True}
        raw_json = reference.with_suffix(".json")
        save_json(raw_json, {"modelId": mid, "inputs": self.input_record, "inputArrayKey": "inputs", "computeProvenance": reuse,
                            "rows": [{**row, "inputSha256": self.input_shas[index],
                                      "nativeLogits": native[index].tolist(), "onnxLogits": onnx_logits[index].tolist()}
                                     for index, row in enumerate(core.prediction_rows(native, self.samples, mid, thresholds))],
                            "maxAbsLogitError": float(np.max(np.abs(native - onnx_logits))),
                            "predictionMismatches": mismatches, "finite": finite, "nonconstant": nonconstant,
                            "parityPassed": passed, "wholeModelChecks": whole_checks})
        candidate = {"modelId": mid, "slot": slot, "training": training, "thresholds": thresholds,
                     "calibration": calibration, "validationLoss": losses, "metrics": metrics, "eligibility": gate,
                     "checkpoint": record(checkpoint), "onnx": {key: exported[key] for key in ["path", "bytes", "sha256"]},
                     "validationReference": record(reference), "validationReferenceJson": record(raw_json),
                     "computeProvenance": reuse, "validationParityPassed": passed,
                     "maxAbsLogitError": float(np.max(np.abs(native - onnx_logits))), "predictionMismatches": mismatches,
                     "normalizationTensorRecords": tensor_records({"feature_mean": model.feature_mean, "feature_scale": model.feature_scale}),
                     "artifactElapsedSeconds": time.perf_counter() - begin,
                     "exportCompleted": {"wallTime": now(), "monotonicSeconds": time.perf_counter()}}
        entry = {"modelId": mid, "inputKind": "image", "onnx": candidate["onnx"], "inputName": "images", "outputName": "logits",
                 "inputShape": [1, 3, 224, 224], "outputShape": [1, 4], "axes": AXES,
                 "preprocess": {**core.PREPROCESS, "views": [{"kind": "full"}], "orientation": "EXIF transpose before crop"},
                 "thresholds": thresholds, "abstention": None, "parity": self.parity,
                 "calibration": {"split": "validation",
                                 "selectionCohort": "new v5 validation48 only; original v5 thresholds preserved" if slot in {"R0", "R2"} else "new v6 validation48 only",
                                 "method": ("original fixed v5 T1 thresholds" if slot == "R0" else "original fixed v5 H2 thresholds") if slot in {"R0", "R2"} else "pooled behavior recall/spec-constrained balanced-accuracy grid",
                                 "details": calibration, "note": "Scores are not calibrated probabilities; no test tuning"},
                 "metadata": {"architecture": "efficientnet_b0", "viewCount": 1, "slot": slot, "headKind": "mlp128",
                              "headParameterCount": head_count, "totalParameterCount": total,
                              "encoderProvenance": self.provenance, "protocol": self.protocol,
                              "fittingSplit": "none; unchanged v5 weights" if slot in {"R0", "R1", "R2", "R3"} else "union train352 only",
                              "selectionSplit": "new v6 validation48 only", "stateFingerprint": fingerprint,
                              "computeProvenance": reuse}}
        self.candidates.append(candidate)
        self.entries.append(entry)
        if not previous:
            self.native_cache[fingerprint] = {"modelId": mid, "native": native, "onnx_logits": onnx_logits, "onnx": candidate["onnx"]}
        save_json(self.output / "candidates" / f"{mid}.json", candidate)
        print(f"EXPORTED {slot} eligible={gate['passed']} valBalancedBCE={losses['balancedBCE']:.8f} bytes={exported['bytes']}", flush=True)
        return candidate
