"""Export a separate, frozen B image graph and optionally a separate fusion head.

No labels are parsed or scored, no parameters are fitted, and no legacy artifact
is written. Pinned training dependencies, including label files, are hashed only.
A successful manifest proves numerical parity on its listed images only. It does
not establish observation accuracy, calibration quality, or operational readiness.
Run from any directory; artifact paths stored by training are repository-relative.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import sys
import time

# Also constrain dependencies that initialize a thread pool during import.
sys.dont_write_bytecode = True
for _name in ("OMP_NUM_THREADS", "MKL_NUM_THREADS", "OPENBLAS_NUM_THREADS"):
    os.environ[_name] = "1"
os.environ["HF_HUB_OFFLINE"] = "1"

import numpy as np
import onnx
import onnxruntime as ort
import torch
from torch import nn

from features import (BASE, LEGACY, ROOT, load_legacy, read, sha, source_snapshot,
                      state_hash, verify_unchanged, write)
from train import AXES, CLASSES, Head, legacy_encoding

ATOL = RTOL = 1e-3
IMAGE_SHAPE = (3, 224, 224)
FEATURES = 7680
FUSION_FEATURES = 18
SOURCE_KINDS = {"real-photo", "synthetic", "mixed", "unspecified"}


def repo_path(value):
    path = Path(value)
    return (path if path.is_absolute() else ROOT / path).resolve()


def checked_hash(path, expected):
    actual = sha(path)
    if actual != expected:
        raise ValueError(f"Checksum mismatch: {path}")
    return actual


def add_hashes(snapshot, more):
    """Never silently replace a previously pinned version of a dependency."""
    for path, digest in more.items():
        key = str(repo_path(path))
        if key in snapshot and snapshot[key] != digest:
            raise ValueError(f"Conflicting frozen dependency: {key}")
        snapshot[key] = digest


def load_parity_manifest(path):
    """Strict whitelist prevents accidentally opening an evaluation label file.

    Contract: schemaVersion=1, purpose=onnx-parity-only, samples containing only
    sampleId/path/sha256 and optional sourceKind. Paths are repository-relative.
    The declared source kind is provenance, not something inferred by this tool.
    """
    path = Path(path)
    document = read(path)
    allowed = {"schemaVersion", "purpose", "sourceKind", "samples"}
    if not isinstance(document, dict) or set(document) - allowed:
        raise ValueError("Expected a labels-free parity manifest; unexpected top-level fields")
    if document.get("schemaVersion") != 1 or document.get("purpose") != "onnx-parity-only":
        raise ValueError("Expected schemaVersion 1 and purpose onnx-parity-only")
    source_kind = document.get("sourceKind", "unspecified")
    if source_kind not in SOURCE_KINDS:
        raise ValueError("Invalid sourceKind")
    rows = document.get("samples")
    if not isinstance(rows, list) or not rows:
        raise ValueError("Parity requires at least one actual image")
    samples, seen_ids, seen_hashes = [], set(), set()
    for row in rows:
        required = {"sampleId", "path", "sha256"}
        if not isinstance(row, dict) or not required <= set(row) or set(row) - (required | {"sourceKind"}):
            raise ValueError("Parity sample must be labels-free: sampleId/path/sha256 only")
        sid, image_path, digest = (row[key] for key in ("sampleId", "path", "sha256"))
        if not all(isinstance(v, str) and v.strip() for v in (sid, image_path, digest)):
            raise ValueError("Parity sample identifiers, paths and SHA256 must be nonempty strings")
        if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            raise ValueError("Expected lowercase SHA256")
        if sid in seen_ids or digest in seen_hashes:
            raise ValueError("Duplicate parity sample ID or image SHA256")
        kind = row.get("sourceKind", source_kind)
        if kind not in SOURCE_KINDS:
            raise ValueError("Invalid sample sourceKind")
        image_path = repo_path(image_path)
        checked_hash(image_path, digest)
        samples.append({"sampleId": sid, "path": str(image_path), "sha256": digest, "sourceKind": kind})
        seen_ids.add(sid)
        seen_hashes.add(digest)
    return samples


def output_path(value, exports_root=None):
    root = (BASE / "exports" if exports_root is None else Path(exports_root)).resolve()
    path = Path(value).resolve()
    if root not in path.parents:
        raise ValueError(f"Output must be a new child of {root}; legacy/training paths are read-only")
    if path.exists():
        raise FileExistsError(f"Refusing to overwrite an export: {path}")
    return path


def assert_frozen(model):
    if any(part.training for part in model.modules()):
        raise ValueError("Every exported module must be in eval mode")
    if any(parameter.requires_grad for parameter in model.parameters()):
        raise ValueError("Every exported parameter must be frozen")


def head_from_checkpoint(checkpoint, expected_inputs):
    if checkpoint.get("classes") != list(CLASSES):
        raise ValueError("Checkpoint class order must be no/yes/unknown")
    if type(checkpoint.get("inputs")) is not int or checkpoint["inputs"] != expected_inputs:
        raise ValueError(f"Checkpoint requires {expected_inputs} inputs")
    if type(checkpoint.get("hidden")) is not int or checkpoint["hidden"] not in (0, 64):
        raise ValueError("Unsupported Head architecture")
    state = checkpoint.get("state_dict")
    if not isinstance(state, dict) or any(not isinstance(v, torch.Tensor) or not torch.isfinite(v).all()
                                          for v in state.values()):
        raise ValueError("Checkpoint state must contain finite tensors")
    model = Head(expected_inputs, checkpoint["hidden"])
    model.load_state_dict(state, strict=True)
    if not (model.scale > 0).all():
        raise ValueError("Head normalization scales must be positive")
    return model.eval().requires_grad_(False)


class ImageClassifier(nn.Module):
    """Uses the independently loaded A copy; never patches the original graph."""

    def __init__(self, prior, head):
        super().__init__()
        if head.mean.numel() != FEATURES:
            raise ValueError("B Head must consume 7680 frozen image features")
        self.prior, self.head = prior, head
        self.eval().requires_grad_(False)

    def forward(self, images, details):
        features, _ = self.prior.feature_outputs(images, details)
        return self.head(features)


def validate_image_inputs(images, details):
    for value in (images, details):
        if (value.dtype != torch.float32 or value.device.type != "cpu" or value.ndim != 4
                or tuple(value.shape[1:]) != IMAGE_SHAPE or value.shape[0] < 1 or not torch.isfinite(value).all()):
            raise ValueError("Expected finite CPU float32 N x 3 x 224 x 224 images/details")
    if images.shape != details.shape:
        raise ValueError("images and details batches must match")


def runtime_correction(variant):
    """Copy frozen runtime parameters, not metrics or a newly fitted correction."""
    mode, correction = variant["calibrationMode"], variant["calibration"]

    def temperature(value):
        if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value <= 0:
            raise ValueError("Calibration temperature must be finite and positive")
        return value

    if mode == "identity" and correction.get("method") == "identity":
        parameters = {"method": "identity"}
    elif mode == "joint-temperature" and correction.get("method") == "joint-temperature":
        parameters = {"method": "joint-temperature", "temperature": temperature(correction.get("temperature"))}
    elif (mode == "factorized" and correction.get("method") == "factorized-temperature-v1"
          and correction.get("classOrder") == list(CLASSES)):
        parameters = {"method": "factorized-temperature-v1", "classOrder": list(CLASSES),
                      "known": {"temperature": temperature(correction["known"].get("temperature"))},
                      "studyGivenKnown": {"temperature": temperature(correction["studyGivenKnown"].get("temperature"))}}
    else:
        raise ValueError("Unsupported or mismatched frozen calibration")
    threshold = variant["threshold"]
    # Training may deliberately select 1.01 to abstain on every photograph.
    if isinstance(threshold, bool) or not isinstance(threshold, (int, float)) or not math.isfinite(threshold) or not 0 <= threshold <= 1.01:
        raise ValueError("Invalid frozen abstention threshold")
    return {"calibrationMode": mode, "calibration": parameters, "threshold": threshold,
            "classOrder": list(CLASSES), "appliedInsideOnnx": False,
            "predictionRule": "argmax (first class on ties); emit unknown if winner is unknown or max probability < threshold",
            "qRule": "null for unknown; otherwise p(yes)/(p(no)+p(yes)), which is positive for an accepted known winner",
            "qMeaning": "Conditional visible study support, not cognitive concentration"}


def runtime_contract(common):
    return {"classOrder": list(CLASSES),
            "imageInputs": {name: {"dtype": "float32", "shape": ["batch", *IMAGE_SHAPE]}
                            for name in ("images", "details")},
            "outputs": {"logits": {"dtype": "float32", "shape": ["batch", 3], "classOrder": list(CLASSES)}},
            "preprocessing": {"implementation": "v15 common.tensor(sample, full|roi), augmentation=0",
                              "decode": "EXIF transpose then RGB; no mirror augmentation",
                              "detailsCrop": "[floor(width*.15), 0, floor(width*.85), height] before letterbox",
                              "letterboxAndNormalization": common.core.PREPROCESS,
                              "corePath": str(Path(common.core.__file__).resolve()),
                              "coreSha256": sha(common.core.__file__)},
            "postprocessingImplementation": {"source": str(Path(__file__).with_name("calibration.py")),
                                              "sha256": sha(Path(__file__).with_name("calibration.py")),
                                              "factorized": "apply_factorized(softmax(raw_logits), calibration)",
                                              "joint-temperature": "softmax(raw_logits / temperature)",
                                              "identity": "softmax(raw_logits)",
                                              "factorizedDetails": {"probabilityNormalization": "divide by row sum before decomposition",
                                                                    "known": "p(no)+p(yes)",
                                                                    "conditional": "p(yes)/known; internal .5 when known=0",
                                                                    "binaryTemperature": "sigmoid(logit(clip(p,1e-15,1-1e-15))/T); preserve exact 0/1; identity for T=1",
                                                                    "recompose": "[known*(1-q),known*q,1-known]"}},
            "fusion": {"inputName": "features", "shape": ["batch", FUSION_FEATURES], "dtype": "float32",
                       "axes": list(AXES), "classOrder": list(CLASSES),
                       "columns": [f"b.rawSoftmax.{c}" for c in CLASSES]
                                  + [f"a.{axis}.{c}" for axis in AXES for c in CLASSES],
                       "aDecisionPolicy": "v15-spatial-repair; one-hot each original yes/no/unknown decision",
                       "bInputCorrection": "none: use raw B softmax, never calibrated or thresholded B",
                       "outputName": "logits", "preserveOriginalAAndBResults": True}}


def make_session(path, input_shapes, output_width):
    options = ort.SessionOptions()
    options.intra_op_num_threads = options.inter_op_num_threads = 1
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    session = ort.InferenceSession(str(path), sess_options=options, providers=["CPUExecutionProvider"])
    actual = {item.name: item for item in session.get_inputs()}
    if set(actual) != set(input_shapes):
        raise ValueError("ONNX input names mismatch")
    for name, shape in input_shapes.items():
        item = actual[name]
        if item.type != "tensor(float)" or len(item.shape) != len(shape) + 1 or tuple(item.shape[1:]) != tuple(shape):
            raise ValueError(f"ONNX input contract mismatch: {name}")
    outputs = session.get_outputs()
    if (len(outputs) != 1 or outputs[0].name != "logits" or outputs[0].type != "tensor(float)"
            or len(outputs[0].shape) != 2 or outputs[0].shape[1] != output_width):
        raise ValueError("ONNX logits contract mismatch")
    return session


def export_graph(model, inputs, path, input_names):
    assert_frozen(model)
    torch.onnx.export(model, inputs, str(path), input_names=input_names, output_names=["logits"],
                      dynamic_axes={name: {0: "batch"} for name in [*input_names, "logits"]},
                      opset_version=17, dynamo=False, do_constant_folding=True)
    graph = onnx.load(str(path), load_external_data=False)
    if any(t.data_location == onnx.TensorProto.EXTERNAL for t in graph.graph.initializer):
        raise ValueError("Expected one self-contained ONNX file, not external tensor data")
    onnx.checker.check_model(graph)


def compare_logits(native, exported, width):
    native, exported = np.asarray(native), np.asarray(exported)
    if native.shape != (1, width) or exported.shape != native.shape or not np.isfinite(native).all() or not np.isfinite(exported).all():
        raise ValueError("Parity requires finite 1 x output-width native and exported logits")
    error = np.abs(native.astype(np.float64) - exported.astype(np.float64))
    allowance = ATOL + RTOL * np.abs(native.astype(np.float64))
    close = error <= allowance
    return {"passed": bool(close.all()), "comparedElements": int(error.size),
            "mismatchedElements": int((~close).sum()), "maxAbsoluteError": float(error.max()),
            "maxRelativeError": float((error / np.maximum(np.abs(native), 1e-12)).max()),
            "relativeErrorDenominatorFloor": 1e-12, "maxToleranceRatio": float((error / allowance).max()),
            "rawArgmaxEqual": bool(native.argmax(1)[0] == exported.argmax(1)[0]),
            "nativeLogits": native[0].tolist(), "onnxLogits": exported[0].tolist()}


def summarize_parity(rows, expected_rows, names):
    if not names or len(set(names)) != len(names):
        raise ValueError("Parity requires unique, nonempty comparison names")
    if len(rows) != expected_rows or expected_rows < 1 or len({r["sampleId"] for r in rows}) != expected_rows:
        raise ValueError("Parity is incomplete or contains duplicate rows")
    methods = {}
    for name in names:
        values = [r["comparisons"][name] for r in rows]
        methods[name] = {"rows": len(values), "passedRows": sum(v["passed"] for v in values),
                         "comparedElements": sum(v["comparedElements"] for v in values),
                         "mismatchedElements": sum(v["mismatchedElements"] for v in values),
                         "maxAbsoluteError": max(v["maxAbsoluteError"] for v in values),
                         "maxRelativeError": max(v["maxRelativeError"] for v in values),
                         "maxToleranceRatio": max(v["maxToleranceRatio"] for v in values),
                         "rawArgmaxEqualRows": sum(v["rawArgmaxEqual"] for v in values)}
    return {"passed": all(v["passedRows"] == expected_rows for v in methods.values())
                       and all(r.get("allFiveADecisionsEqual", True) for r in rows),
            "rows": expected_rows, "batchSizesTested": [1], "atol": ATOL, "rtol": RTOL,
            "reference": "native", "methods": methods,
            "aDecisionRowsCompared": sum("allFiveADecisionsEqual" in r for r in rows),
            "aDecisionRowsEqual": sum(r.get("allFiveADecisionsEqual", False) for r in rows),
            "scope": "Numeric conversion parity only; no observation labels or accuracy denominator"}


def publish_manifest(out, manifest):
    """Publish the complete success marker last, without overwriting old exports."""
    if (manifest.get("status") != "parity-passed" or manifest.get("operationalReady") is not False
            or manifest.get("sourceHashesUnchanged") is not True or manifest.get("modelStateUnchanged") is not True
            or manifest.get("parity", {}).get("passed") is not True or manifest["parity"].get("rows", 0) < 1
            or not manifest["parity"].get("methods")
            or any(m.get("rows") != manifest["parity"]["rows"] or m.get("passedRows") != m.get("rows")
                   or m.get("comparedElements", 0) < 1 or m.get("mismatchedElements") != 0
                   for m in manifest["parity"]["methods"].values())):
        raise ValueError("Cannot publish a successful manifest without completed parity/integrity checks")
    pending = out / ".manifest.pending.json"
    write(pending, manifest)
    # Atomic, exclusive link: readers never see a partly serialized success file.
    os.link(pending, out / "manifest.json")
    pending.unlink()


def run(args):
    torch.set_num_threads(1)
    torch.set_num_interop_threads(1)
    started = time.monotonic()
    out = output_path(args.out)
    out.mkdir(parents=True, exist_ok=False)
    rows, frozen = [], {}
    try:
        training = repo_path(args.training)
        manifest_path = repo_path(args.parity_manifest)
        source_paths = [training / "result.json", training / "pre-fit.json", manifest_path,
                        Path(__file__), Path(__file__).with_name("train.py"),
                        Path(__file__).with_name("features.py"), Path(__file__).with_name("calibration.py")]
        add_hashes(frozen, {str(p): sha(p) for p in source_paths})
        result, fit = read(training / "result.json"), read(training / "pre-fit.json")
        if result.get("selectedVariant") not in (None, "b", "a+b"):
            raise ValueError("Unsupported selectedVariant; export must not choose a new winner")
        samples = load_parity_manifest(manifest_path)
        add_hashes(frozen, {s["path"]: s["sha256"] for s in samples})
        # Tie the loaded encoder to the exact feature cache used to fit B. Do not
        # open the feature rows, training labels, predictions, or any test labels.
        feature_index = repo_path(fit["featureIndex"]["path"])
        checked_hash(feature_index, fit["featureIndex"]["sha256"])
        cache_before_path = feature_index.parent / "before.json"
        add_hashes(frozen, {str(feature_index): sha(feature_index), str(cache_before_path): sha(cache_before_path)})
        cache_before = read(cache_before_path)
        add_hashes(frozen, cache_before["sources"])
        add_hashes(frozen, fit["sources"])
        add_hashes(frozen, source_snapshot())
        # Include the unversioned base Python preprocessing source as well.
        for folder in (ROOT / "experiments").glob("web-vision-classifiers*"):
            add_hashes(frozen, {str(p): sha(p) for p in folder.rglob("*.py")})
        names = ["b", "a+b"] if args.include_fusion else ["b"]
        heads, corrections, checkpoint_records = {}, {}, {}
        for name in names:
            if name not in result["variants"]:
                raise ValueError(f"Requested variant has no trained checkpoint: {name}")
            item = result["variants"][name]
            path = repo_path(item["checkpoint"])
            checked_hash(path, item["checkpointSha256"])
            add_hashes(frozen, {str(path): item["checkpointSha256"]})
            corrections[name] = runtime_correction(item)
            checkpoint_records[name] = {"path": str(path), "sha256": item["checkpointSha256"]}
        verify_unchanged(frozen)
        legacy, common, loaded = load_legacy()
        add_hashes(frozen, loaded)
        if state_hash(legacy) != cache_before["stateHash"]:
            raise ValueError("Legacy state differs from the encoder used for B training features")
        for name in names:
            checkpoint = torch.load(checkpoint_records[name]["path"], map_location="cpu", weights_only=True)
            heads[name] = head_from_checkpoint(checkpoint, FEATURES if name == "b" else FUSION_FEATURES)
        model = ImageClassifier(legacy.prior, heads["b"])
        models = {"legacy": legacy, "b": heads["b"], **({"a+b": heads["a+b"]} if args.include_fusion else {})}
        states = {name: state_hash(value) for name, value in models.items()}
        for value in models.values():
            assert_frozen(value)
        verify_unchanged(frozen)
        contract = runtime_contract(common)
        write(out / "before-export.json", {"sources": frozen, "modelStates": states, "samples": samples,
              "trainingSelectedVariant": result.get("selectedVariant"), "exportedVariants": names,
              "checkpoints": checkpoint_records, "contract": contract, "operationalReady": False})
        first = samples[0]
        images, details = (common.tensor(first, view)[None] for view in ("full", "roi"))
        validate_image_inputs(images, details)
        with torch.inference_mode():
            export_graph(model, (images, details), out / "b.onnx", ["images", "details"])
            if args.include_fusion:
                export_graph(heads["a+b"], (torch.zeros(1, FUSION_FEATURES),), out / "fusion.onnx", ["features"])
        b_session = make_session(out / "b.onnx", {"images": IMAGE_SHAPE, "details": IMAGE_SHAPE}, 3)
        selection = policies = a_session = fusion_session = None
        if args.include_fusion:
            fusion_session = make_session(out / "fusion.onnx", {"features": (FUSION_FEATURES,)}, 3)
            a_session = make_session(LEGACY / "training/run1/v15-selected.onnx",
                                     {"images": IMAGE_SHAPE, "details": IMAGE_SHAPE}, 68)
            selection = common.read(LEGACY / "training/run1/selection.json")
            policies = common.policies()
        onnx_files = {"b": out / "b.onnx", **({"a+b": out / "fusion.onnx"} if args.include_fusion else {})}
        output_hashes = {str(p): sha(p) for p in onnx_files.values()}
        for sample in samples:
            images, details = (common.tensor(sample, view)[None] for view in ("full", "roi"))
            validate_image_inputs(images, details)
            inputs = {"images": images.numpy(), "details": details.numpy()}
            with torch.inference_mode():
                features, prior_logits = legacy.prior.feature_outputs(images, details)
                b_native = heads["b"](features).numpy()
            b_onnx = b_session.run(["logits"], inputs)[0]
            row = {**sample, "fullInputSha256": hashlib.sha256(inputs["images"].tobytes()).hexdigest(),
                   "roiInputSha256": hashlib.sha256(inputs["details"].tobytes()).hexdigest(),
                   "comparisons": {"b": compare_logits(b_native, b_onnx, 3)}}
            if args.include_fusion:
                with torch.inference_mode():
                    a_native = torch.cat((prior_logits, legacy.phone(features), legacy.reading(features)), 1).numpy()
                a_onnx = a_session.run(["logits"], inputs)[0]
                native_a_decisions = common.decisions(a_native[0], selection, *policies)["v15-spatial-repair"]
                onnx_a_decisions = common.decisions(a_onnx[0], selection, *policies)["v15-spatial-repair"]
                row["aNativeDecisions"], row["aOnnxDecisions"] = native_a_decisions, onnx_a_decisions
                row["allFiveADecisionsEqual"] = native_a_decisions == onnx_a_decisions
                row["comparisons"]["a-unchanged"] = compare_logits(a_native, a_onnx, 68)
                native_input = torch.cat((torch.softmax(torch.from_numpy(b_native), 1),
                                          legacy_encoding([{"aPredictions": native_a_decisions}])), 1)
                linked_input = torch.cat((torch.softmax(torch.from_numpy(b_onnx), 1),
                                          legacy_encoding([{"aPredictions": onnx_a_decisions}])), 1)
                with torch.inference_mode():
                    fusion_native = heads["a+b"](native_input).numpy()
                fusion_onnx = fusion_session.run(["logits"], {"features": native_input.numpy()})[0]
                linked_onnx = fusion_session.run(["logits"], {"features": linked_input.numpy()})[0]
                row["comparisons"]["fusion-head"] = compare_logits(fusion_native, fusion_onnx, 3)
                row["comparisons"]["fusion-linked"] = compare_logits(fusion_native, linked_onnx, 3)
            rows.append(row)
            if any(not v["passed"] for v in row["comparisons"].values()) or not row.get("allFiveADecisionsEqual", True):
                raise RuntimeError(f"Native/ONNX parity failed for {sample['sampleId']}")
            print(json.dumps({"parityRows": len(rows), "total": len(samples)}), flush=True)
        methods = ["b", "a-unchanged", "fusion-head", "fusion-linked"] if args.include_fusion else ["b"]
        parity = summarize_parity(rows, len(samples), methods)
        write(out / "parity.json", {"summary": parity, "rows": rows})
        verify_unchanged(frozen)
        verify_unchanged(output_hashes)
        for name, value in models.items():
            assert_frozen(value)
            if state_hash(value) != states[name]:
                raise RuntimeError(f"In-memory model parameters/buffers changed: {name}")
        after = {p: sha(p) for p in frozen}
        if after != frozen:
            raise RuntimeError("Frozen dependencies changed while recording final hashes")
        write(out / "after-export.json", {"sources": after, "modelStates": states,
              "sourceHashesUnchanged": True, "modelStateUnchanged": True})
        manifest = {"schemaVersion": 1, "status": "parity-passed", "operationalReady": False,
                    "completedAtUtc": datetime.now(timezone.utc).isoformat(),
                    "trainingResult": {"path": str(training / "result.json"), "sha256": frozen[str(training / "result.json")]},
                    "trainingSelectedVariant": result.get("selectedVariant"),
                    "bestDiagnosticVariant": result.get("bestDiagnosticVariant"),
                    "exportDoesNotSelectOrPromoteVariants": True,
                    "variants": {name: {"onnx": {"path": str(path), "sha256": output_hashes[str(path)], "bytes": path.stat().st_size},
                                        "checkpoint": checkpoint_records[name], "postprocessing": corrections[name],
                                        "selectedDuringDevelopment": name == result.get("selectedVariant"),
                                        "graphScope": "images-to-raw-logits" if name == "b" else "18-features-to-raw-logits"}
                                 for name, path in onnx_files.items()},
                    "contract": contract, "parity": parity,
                    "parityEvidence": {"path": str(out / "parity.json"), "sha256": sha(out / "parity.json")},
                    "sourceHashesUnchanged": True, "modelStateUnchanged": True,
                    "before": {"path": str(out / "before-export.json"), "sha256": sha(out / "before-export.json")},
                    "after": {"path": str(out / "after-export.json"), "sha256": sha(out / "after-export.json")},
                    "runtime": {"device": "cpu", "torchThreads": 1, "torchInteropThreads": 1,
                                "ortIntraThreads": 1, "ortInterThreads": 1, "torch": torch.__version__,
                                "onnx": onnx.__version__, "onnxruntime": ort.__version__, "opset": 17},
                    "seconds": time.monotonic() - started,
                    "limitations": ["Numeric parity does not establish model or calibration accuracy.",
                                    "Labels-free images are not scored; no independent final-test claim.",
                                    "Browser preprocessing, calibration and WASM/WebGPU parity remain unverified.",
                                    "Existing A predictions stay unchanged; no existing artifact is overwritten."]}
        publish_manifest(out, manifest)
        print(json.dumps({"status": manifest["status"], "out": str(out), "parity": parity, "operationalReady": False}), flush=True)
        return manifest
    except BaseException as exc:
        # Failed exports may retain graphs for diagnosis, never a success marker.
        if not (out / "manifest.json").exists():
            after_failure = {}
            for path in frozen:
                try:
                    after_failure[path] = sha(path)
                except OSError:
                    after_failure[path] = None
            write(out / "failure.json", {"status": "failed", "operationalReady": False,
                  "errorType": type(exc).__name__, "error": str(exc), "completedParityRows": len(rows),
                  "parityRows": rows, "successManifestWritten": False,
                  "sourcesBefore": frozen, "sourcesAfter": after_failure,
                  "changedSources": [p for p, digest in frozen.items() if after_failure[p] != digest]})
        raise


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--training", type=Path, required=True, help="Frozen training run with result.json/pre-fit.json")
    parser.add_argument("--parity-manifest", type=Path, required=True,
                        help="Labels-free {schemaVersion:1,purpose:onnx-parity-only,samples:[{sampleId,path,sha256}]}")
    parser.add_argument("--out", type=Path, required=True, help="New directory under .local/focus-observation-v1/exports/")
    parser.add_argument("--include-fusion", action="store_true", help="Also export/test separate A+B fusion head; no promotion to selected model")
    return parser


if __name__ == "__main__":
    run(build_parser().parse_args())
