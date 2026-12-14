"""Offline, immutable TinyCLIP features alongside the original A observations.

Only the CLI's extraction path creates an ORT session. Imports and derivations
do not load models. The legacy scripts' pinned preprocessing functions are
compiled in isolated namespaces; their imports, training and main never run.
"""
from __future__ import annotations

import argparse
import ast
import copy
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import time

import numpy as np
from PIL import Image, ImageEnhance, ImageOps

ROOT = Path(__file__).resolve().parents[2]
BASE = ROOT / ".local/focus-observation-v1"
OUTPUT_ROOT = BASE / "encoder-features"
MODEL = ROOT / ".local/vision-classifiers-v1/clip/export/tinyclip-visual-embedding.onnx"
MODEL_SHA = "0c0dc84f851b55901cfaadf18b52c77338c530cf2fb22d0409eeebb33b488ea5"
PREPARE = ROOT / "experiments/web-vision-classifiers/clip/prepare.py"
PREPARE_SHA = "5204bf3c98821ae2d046f63c603e81e865dfab7e8571f89638b1a5bd866cd99f"
CORE = ROOT / "experiments/web-vision-classifiers/python/core.py"
CORE_SHA = "5d5c304921a5121a32da52994259afb5a6bc6f6d0a5a3b5f6f420c27e17cae1a"
ROI_SOURCE = ROOT / "experiments/web-vision-classifiers-v8/common.py"
ROI_SHA = "d24dd11d956a39a6d9129d4904a12a7ca46a636b3286e229e73bbbbea048c9bd"
A_CORE = ROOT / "experiments/web-vision-classifiers-v2/training/core.py"
A_CORE_SHA = "b77c67b30693519c22700d2ac571b98ea82d05694eb3e50263cd8bf5527ceb14"
A_MODEL = ROOT / ".local/vision-classifiers-v15/training/run1/v15-selected.pt"
A_MODEL_SHA = "c9b48d57f45ae689834dd6fe4e088bf692c7f54419c30ff29542d7fba231334f"
A_ONNX = ROOT / ".local/vision-classifiers-v15/training/run1/v15-selected.onnx"
A_ONNX_SHA = "f324569ed7981995c6bb3b937f8dd23223af949de2f04a690c2cd64d6d276b3c"
AXES = ("person_visible", "head_down", "phone_interaction", "reading_or_writing", "desk_resting")
MEAN = [0.48145466, 0.4578275, 0.40821073]
STD = [0.26862954, 0.26130258, 0.27577711]
NORM_ATOL = 1e-4


def sha(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read(path):
    return json.loads(Path(path).read_text())


def write(path, value):
    with Path(path).open("x") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2, allow_nan=False)
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())


def add_pin(sources, path, expected):
    path = str(Path(path).resolve())
    if not isinstance(expected, str) or len(expected) != 64 or any(c not in "0123456789abcdef" for c in expected):
        raise ValueError(f"Invalid SHA256: {path}")
    if path in sources and sources[path] != expected:
        raise ValueError(f"Conflicting source identity: {path}")
    sources[path] = expected


def verify(sources):
    for path, expected in sources.items():
        if not Path(path).is_file() or sha(path) != expected:
            raise ValueError(f"Frozen source checksum mismatch: {path}")


def fixed_sources():
    return {str(p.resolve()): value for p, value in (
        (MODEL, MODEL_SHA), (PREPARE, PREPARE_SHA), (CORE, CORE_SHA), (ROI_SOURCE, ROI_SHA))}


def _function(path, name, namespace):
    tree = ast.parse(path.read_text(), filename=str(path))
    definitions = [n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == name]
    if len(definitions) != 1 or definitions[0].decorator_list:
        raise ValueError(f"Unexpected pinned function: {path}:{name}")
    exec(compile(ast.Module(body=definitions, type_ignores=[]), str(path), "exec"), namespace)
    return namespace[name]


def _literal(path, name):
    values = [n.value for n in ast.parse(path.read_text()).body
              if isinstance(n, ast.Assign) and any(isinstance(t, ast.Name) and t.id == name for t in n.targets)]
    if len(values) != 1:
        raise ValueError(f"Unexpected pinned literal: {path}:{name}")
    return ast.literal_eval(values[0])


def load_preprocessing():
    """Reuse just the pinned function bodies, never importing core/train/torch."""
    verify({str(PREPARE): PREPARE_SHA, str(CORE): CORE_SHA, str(ROI_SOURCE): ROI_SHA})
    core_params, clip_params = _literal(CORE, "PREPROCESS"), _literal(PREPARE, "PREPROCESS")
    if (clip_params["mean"] != MEAN or clip_params["std"] != STD
            or any(p["size"] != 224 or p["paddingValue"] != 114 for p in (core_params, clip_params))
            or _literal(ROI_SOURCE, "ROI") != (.15, 0, .85, 1)):
        raise ValueError("Pinned preprocessing contract changed")
    resize = _function(CORE, "bilinear_letterbox_rgb", {"np": np, "math": math, "PREPROCESS": core_params})
    reference = _function(PREPARE, "input_array", {
        "np": np, "Path": Path, "Image": Image, "ImageOps": ImageOps, "ImageEnhance": ImageEnhance,
        "PREPROCESS": clip_params, "bilinear_letterbox_rgb": resize})
    return resize, reference


def preprocessing_contract(views):
    definitions = {"full": {"kind": "full"}, "roi": {
        "kind": "crop", "left": .15, "top": 0, "right": .85, "bottom": 1,
        "coordinateSpace": "EXIF-transposed RGB image before resizing", "rounding": "floor"}}
    if tuple(views) not in (("full",), ("full", "roi")):
        raise ValueError("Unsupported ordered views")
    return {
        "decode": "Pillow EXIF transpose then RGB", "size": 224, "paddingValue": 114,
        "resize": "letterbox", "interpolation": "bilinear", "resizeRounding": "floor(x+0.5)",
        "paddingAlignment": "center with floor(left/top)",
        "bilinearSampling": "half-pixel, clamp edges, float64 accumulation, floor(v+0.5) Uint8",
        "inputNormalization": {"rescale": "RGB/255", "mean": MEAN, "std": STD,
                               "arithmetic": "float64 then float32", "layout": "NCHW"},
        "views": [definitions[v] for v in views],
        "outputNormalization": {"perView": "graph z/sqrt(sum(z^2,axis=-1,keepdims=1))",
                                "perViewDimension": 512, "l2Atol": NORM_ATOL,
                                "concatenationOrder": list(views), "afterConcatenation": "none"},
        "sourceSha256": {"clip/prepare.py": PREPARE_SHA, "python/core.py": CORE_SHA,
                         "v8/common.py:roi": ROI_SHA},
    }


def tiny_pipeline(views=("full", "roi")):
    return {"kind": "tinyclip-full-roi-v1" if len(views) == 2 else "tinyclip-full-v1",
            "modelSha256": MODEL_SHA, "preprocessing": preprocessing_contract(views)}


def legacy_pipeline(before):
    # Legacy caches have no featurePipeline field; require the exact frozen A
    # model and preprocessing provenance instead of trusting 7,680 dimensions.
    sources = {str(Path(p).resolve()): value for p, value in before["sources"].items()}
    for path, expected in ((A_MODEL, A_MODEL_SHA), (A_ONNX, A_ONNX_SHA),
                           (ROI_SOURCE, ROI_SHA), (A_CORE, A_CORE_SHA)):
        if sources.get(str(path.resolve())) != expected:
            raise ValueError(f"Legacy feature provenance mismatch: {path}")
    return {"kind": "legacy-v15-frozen-7680-v1", "modelSha256": A_MODEL_SHA,
            "preprocessing": {
                "decode": "Pillow EXIF transpose then RGB",
                "parameters": _literal(A_CORE, "PREPROCESS"),
                "views": preprocessing_contract(("full", "roi"))["views"],
                "sourceSha256": {"v2/training/core.py": A_CORE_SHA, "v8/common.py": ROI_SHA},
                "output": "prior.feature_outputs(full,roi)[0], unchanged cached 7680 features"}}


def prepare_views(path, resize):
    with Image.open(path) as original:
        image = ImageOps.exif_transpose(original).convert("RGB")
    width, height = image.size
    box = (math.floor(width * .15), 0, math.floor(width * .85), height)
    if box[2] <= box[0] or height < 1:
        raise ValueError("ROI has no pixels")
    tensors = {}
    for view, pixels in (("full", image), ("roi", image.crop(box))):
        rgb = resize(np.asarray(pixels, dtype=np.uint8))
        normalized = (rgb.astype(np.float64) / 255.0 - np.asarray(MEAN)) / np.asarray(STD)
        tensors[view] = normalized.transpose(2, 0, 1).astype(np.float32)[None].copy()
    return tensors, {"decodedRgbSize": [width, height], "roiPixelBox": list(box)}


def create_session():
    import onnxruntime as ort
    verify({str(MODEL): MODEL_SHA})
    options = ort.SessionOptions()
    options.intra_op_num_threads = options.inter_op_num_threads = 1
    session = ort.InferenceSession(str(MODEL), sess_options=options, providers=["CPUExecutionProvider"])
    inputs, outputs = session.get_inputs(), session.get_outputs()
    actual_options = session.get_session_options()
    def compatible(shape, expected):
        return len(shape) == len(expected) and all(
            d is None or isinstance(d, str) or (type(d) is int and d == n) for d, n in zip(shape, expected))
    if (session.get_providers() != ["CPUExecutionProvider"] or len(inputs) != 1 or len(outputs) != 1
            or inputs[0].name != "pixel_values" or outputs[0].name != "image_embeds"
            or inputs[0].type != "tensor(float)" or outputs[0].type != "tensor(float)"
            or not compatible(inputs[0].shape, [1, 3, 224, 224])
            or not compatible(outputs[0].shape, [1, 512]) or outputs[0].shape[1] != 512
            or actual_options.intra_op_num_threads != 1 or actual_options.inter_op_num_threads != 1):
        raise ValueError("TinyCLIP runtime I/O/provider contract mismatch")
    return session, {"provider": "CPUExecutionProvider", "runtimeVersion": ort.__version__,
                     "intraOpThreads": 1, "interOpThreads": 1}


def validate_embeddings(values, dimensions):
    values = np.asarray(values)
    if values.ndim != 2 or values.shape[1] != dimensions or values.dtype != np.float32 or not np.isfinite(values).all():
        raise ValueError("Invalid TinyCLIP embedding shape/dtype/value")
    if dimensions not in (512, 1024):
        raise ValueError("Unsupported TinyCLIP dimensions")
    norms = np.linalg.norm(values.reshape(-1, 512).astype(np.float64), axis=1)
    if not np.allclose(norms, 1.0, atol=NORM_ATOL, rtol=0):
        raise ValueError("TinyCLIP per-view L2 normalization mismatch")
    return float(np.max(np.abs(norms - 1))) if len(norms) else 0.0


def load_cache(directory):
    directory = Path(directory).resolve()
    if (directory / "failure.json").exists():
        raise ValueError("Refusing failed source cache")
    sources = {}
    for filename in ("index.json", "before.json"):
        path = directory / filename
        add_pin(sources, path, sha(path))
    index, before = read(directory / "index.json"), read(directory / "before.json")
    if not isinstance(before.get("sources"), dict) or not before["sources"]:
        raise ValueError("Missing original source provenance")
    for mapping in (before["sources"], before.get("manifests", {})):
        for path, expected in mapping.items():
            add_pin(sources, path, expected)
    for filename, key in (("features.npy", "featuresSha256"), ("a-logits.npy", "aLogitsSha256")):
        add_pin(sources, directory / filename, index[key])
    rows, seen = index["rows"], set()
    if (index.get("schemaVersion") != 1 or not rows or type(index.get("featureDimension")) is not int
            or index["featureDimension"] < 1 or index.get("aLogitDimension") != 68):
        raise ValueError("Invalid cache dimensions/empty rows")
    for i, row in enumerate(rows):
        sid = row["sampleId"]
        if not isinstance(sid, str) or not sid or sid in seen or type(row["index"]) is not int or row["index"] != i:
            raise ValueError("Cache IDs/order/index mismatch")
        seen.add(sid)
        if set(row["aPredictions"]) != set(AXES) or any(v not in ("yes", "no", "unknown") for v in row["aPredictions"].values()):
            raise ValueError("Invalid original A five-axis decisions")
        add_pin(sources, row["path"], row["sha256"])
    verify(sources)
    features = np.load(directory / "features.npy", allow_pickle=False, mmap_mode="r")
    logits = np.load(directory / "a-logits.npy", allow_pickle=False, mmap_mode="r")
    for values, dim in ((features, index["featureDimension"]), (logits, 68)):
        if values.shape != (len(rows), dim) or values.dtype != np.float32 or not np.isfinite(values).all():
            raise ValueError("Cache array shape/dtype/value mismatch")
    return {"directory": directory, "index": index, "before": before, "sources": sources,
            "features": features, "logits": logits}


def require_legacy(cache):
    if cache["index"]["featureDimension"] != 7680:
        raise ValueError("Expected the original 7,680-dimensional A cache")
    expected = legacy_pipeline(cache["before"])
    if cache["index"].get("featurePipeline") not in (None, expected):
        raise ValueError("Another encoder cannot masquerade as legacy A")
    return expected


def require_tiny(cache):
    if cache["index"]["featureDimension"] != 1024 or cache["index"].get("featurePipeline") != tiny_pipeline():
        raise ValueError("Expected exact TinyCLIP full/ROI feature pipeline")
    validate_embeddings(cache["features"], 1024)


def _count(rows, limit):
    if limit is None:
        return len(rows)
    if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= len(rows):
        raise ValueError("limit must be between 1 and the source row count")
    return limit


def _new_output(out):
    out, root = Path(out).resolve(), OUTPUT_ROOT.resolve()
    if out == root or not out.is_relative_to(root):
        raise ValueError(f"Output must be a new directory below {root}")
    out.mkdir(parents=True, exist_ok=False)
    return out


def _merge_sources(*mappings):
    result = {}
    for mapping in mappings:
        for path, expected in mapping.items():
            add_pin(result, path, expected)
    return result


def _save_arrays(out, features, logits):
    for name, values in (("features.npy", features), ("a-logits.npy", logits)):
        with (out / name).open("xb") as stream:
            np.save(stream, np.ascontiguousarray(values, dtype=np.float32), allow_pickle=False)


def _finish(out, rows, features, logits, pipeline, sources, summary):
    _save_arrays(out, features, logits)
    index = {"schemaVersion": 1, "rows": rows, "featureDimension": features.shape[1],
             "featurePipeline": pipeline, "aLogitDimension": 68,
             "featuresSha256": sha(out / "features.npy"), "aLogitsSha256": sha(out / "a-logits.npy")}
    verify(sources)
    write(out / "summary.json", {**summary, "samples": len(rows), "featureDimension": features.shape[1],
          "sourceHashesUnchanged": True, "originalACopiedUnchanged": True,
          "operationalReady": False, "finalTest": False,
          "completedAtUtc": datetime.now(timezone.utc).isoformat()})
    # index.json is the only completion marker; an interrupted/failed write
    # leaves a pending file, never an apparently usable cache.
    pending = out / ".index.pending.json"
    write(pending, index)
    verify(sources)
    os.replace(pending, out / "index.json")
    return index


def _failed(out, error):
    write(out / "failure.json", {"status": "failed", "errorType": type(error).__name__,
          "error": str(error), "operationalReady": False, "completedAtUtc": datetime.now(timezone.utc).isoformat()})


def extract_cache(source_cache, out, limit=None):
    out = _new_output(out)
    started = time.monotonic()
    session = None
    try:
        cache = load_cache(source_cache)
        require_legacy(cache)
        count = _count(cache["index"]["rows"], limit)
        sources = _merge_sources(cache["sources"], fixed_sources(), {str(Path(__file__).resolve()): sha(__file__)})
        verify(sources)
        write(out / "before.json", {"sources": sources, "sourceCache": str(cache["directory"]),
              "samples": count, "sourceSamples": len(cache["index"]["rows"]), "limit": limit,
              "finalTest": False, "featurePipeline": tiny_pipeline(),
              "exposure": cache["before"].get("exposure", "Source exposure unchanged; extraction is not evaluation.")})
        resize, reference = load_preprocessing()
        init_started = time.monotonic()
        session, runtime = create_session()
        runtime["initializationSeconds"] = time.monotonic() - init_started
        rows, features, norm_errors = [], [], []
        for i, original in enumerate(cache["index"]["rows"][:count]):
            inputs, pixels = prepare_views(original["path"], resize)
            if not np.array_equal(inputs["full"], reference(Path(original["path"]), augmentation=0)):
                raise ValueError(f"Original TinyCLIP full-input parity failed: {original['sampleId']}")
            embeddings, views = [], {}
            for view in ("full", "roi"):
                t0 = time.monotonic()
                embedding = session.run(["image_embeds"], {"pixel_values": inputs[view]})[0]
                if embedding.shape != (1, 512):
                    raise ValueError("Unexpected embedding batch size")
                norm_errors.append(validate_embeddings(embedding, 512))
                embeddings.append(embedding[0].copy())
                views[view] = {"inputShape": list(inputs[view].shape),
                               "inputSha256": hashlib.sha256(inputs[view].tobytes()).hexdigest(),
                               "embeddingSha256": hashlib.sha256(embedding[0].tobytes()).hexdigest(),
                               "l2Norm": float(np.linalg.norm(embedding[0].astype(np.float64))),
                               "inferenceSeconds": time.monotonic() - t0}
            features.append(np.concatenate(embeddings))
            # Original fullInputSha256/roiInputSha256 remain A input hashes.
            # B's differently normalized input hashes live in their own field.
            rows.append({**copy.deepcopy(original), "index": i,
                         "encoderViews": views, "encoderPixels": pixels})
            if (i + 1) % 128 == 0 or i + 1 == count:
                print(json.dumps({"extracted": i + 1, "total": count}), flush=True)
        del session
        session = None
        features = np.asarray(features, dtype=np.float32)
        validate_embeddings(features, 1024)
        return _finish(out, rows, features, cache["logits"][:count].copy(), tiny_pipeline(), sources,
                       {"operation": "extract", "runtime": runtime, "inferenceCalls": count * 2,
                        "fullPreprocessingExactParityRows": count, "maxPerViewL2Error": max(norm_errors),
                        "concatenationL2NormalizationApplied": False,
                        "sessionReleasedBeforeCompletion": True, "seconds": time.monotonic() - started})
    except BaseException as error:
        if session is not None:
            del session
        _failed(out, error)
        raise


def derive_cache(source_cache, out, mode, legacy_cache=None, limit=None):
    """Copy/slice/concatenate existing features; never instantiate an encoder."""
    out = _new_output(out)
    started = time.monotonic()
    try:
        cache = load_cache(source_cache)
        require_tiny(cache)
        count = _count(cache["index"]["rows"], limit)
        rows = copy.deepcopy(cache["index"]["rows"][:count])
        sources = _merge_sources(cache["sources"], {str(Path(__file__).resolve()): sha(__file__)})
        if mode == "full":
            if legacy_cache is not None:
                raise ValueError("full derivation does not accept legacy-cache")
            features, pipeline = cache["features"][:count, :512].copy(), tiny_pipeline(("full",))
            for row in rows:
                row["encoderViews"] = {"full": row["encoderViews"]["full"]}
        elif mode == "legacy-concat":
            if legacy_cache is None:
                raise ValueError("legacy-concat requires legacy-cache")
            legacy = load_cache(legacy_cache)
            legacy_identity = require_legacy(legacy)
            legacy_count = _count(legacy["index"]["rows"], limit)
            if legacy_count != count:
                raise ValueError("Legacy/TinyCLIP row counts must match; use explicit limit for a matching prefix")
            for a, b in zip(legacy["index"]["rows"][:count], rows):
                if any(a.get(k) != b.get(k) for k in ("index", "sampleId", "sha256", "aPredictions",
                                                     "fullInputSha256", "roiInputSha256")):
                    raise ValueError("Legacy/TinyCLIP row identity/order/A-decision mismatch")
            if not np.array_equal(legacy["logits"][:count], cache["logits"][:count]):
                raise ValueError("Legacy/TinyCLIP A logits mismatch")
            sources = _merge_sources(sources, legacy["sources"])
            features = np.concatenate((legacy["features"][:count], cache["features"][:count]), axis=1)
            pipeline = {"kind": "legacy-v15+tinyclip-full-roi-v1",
                        "modelSha256": {"legacyV15": A_MODEL_SHA, "tinyclip": MODEL_SHA},
                        "preprocessing": {"components": [legacy_identity, tiny_pipeline()],
                                          "columnRanges": [{"kind": "legacyV15", "start": 0, "stop": 7680},
                                                           {"kind": "tinyclip", "start": 7680, "stop": 8704}],
                                          "afterConcatenation": "none"}}
        else:
            raise ValueError(f"Unsupported derivation: {mode}")
        for i, row in enumerate(rows):
            row["index"] = i
        verify(sources)
        write(out / "before.json", {"sources": sources, "sourceCache": str(cache["directory"]),
              "legacyCache": str(Path(legacy_cache).resolve()) if legacy_cache is not None else None,
              "samples": count, "sourceSamples": len(cache["index"]["rows"]), "limit": limit,
              "finalTest": False, "featurePipeline": pipeline,
              "exposure": cache["before"].get("exposure", "Source exposure unchanged; derivation is not evaluation.")})
        return _finish(out, rows, features, cache["logits"][:count].copy(), pipeline, sources,
                       {"operation": "derive", "mode": mode, "inferenceCalls": 0,
                        "concatenationL2NormalizationApplied": False, "seconds": time.monotonic() - started})
    except BaseException as error:
        _failed(out, error)
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-cache", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--limit", type=int)
    parser.add_argument("--derive", choices=("full", "legacy-concat"))
    parser.add_argument("--legacy-cache", type=Path)
    args = parser.parse_args()
    if args.derive:
        derive_cache(args.source_cache, args.out, args.derive, args.legacy_cache, args.limit)
    elif args.legacy_cache is not None:
        parser.error("--legacy-cache requires --derive legacy-concat")
    else:
        extract_cache(args.source_cache, args.out, args.limit)


if __name__ == "__main__":
    main()
