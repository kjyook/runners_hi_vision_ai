"""Isolated v2 spatial-view research; all cached v1 artifacts remain read-only."""

from __future__ import annotations

import hashlib
import json
import math
import os
import platform
import random
import resource
import sys
from datetime import datetime, timezone
from pathlib import Path

sys.dont_write_bytecode = True
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("HF_HUB_DISABLE_TELEMETRY", "1")
os.environ.setdefault("HF_HUB_DISABLE_IMPLICIT_TOKEN", "1")

import numpy as np
import onnx
import onnxruntime as ort
import PIL
import psutil
import timm
import torch
from PIL import Image, ImageEnhance, ImageOps
from safetensors.torch import load_file
from torch import nn

ROOT = Path(__file__).resolve().parents[3]
AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
MODEL_NAMES = ["mobilenetv3_small_100", "efficientnet_b0"]
MODEL_IDS = {"mobilenetv3_small_100": "mobilenetv3-small", "efficientnet_b0": "efficientnet-b0"}
PREPROCESS = {
    "size": 224, "paddingValue": 114,
    "mean": [0.485, 0.456, 0.406], "std": [0.229, 0.224, 0.225],
    "resize": "letterbox", "interpolation": "bilinear",
    "resizeRounding": "floor(x+0.5)", "paddingAlignment": "center with floor(left/top)",
    "bilinearSampling": "half-pixel, clamp edges, float64 accumulation, floor(v+0.5) Uint8",
}
VIEWS = [{"kind": "full"}, {"kind": "crop", "left": 0, "top": 0.35, "right": 1, "bottom": 1, "rounding": "floor"}]


def now():
    return datetime.now(timezone.utc).isoformat()


def save_json(path, value, exclusive=False):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x" if exclusive else "w") as stream:
        stream.write(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
        stream.flush()
        os.fsync(stream.fileno())


def sha256(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def file_record(path):
    path = Path(path).resolve()
    return {"path": str(path), "bytes": path.stat().st_size, "sha256": sha256(path)}


def verify_record(record):
    if file_record(record["path"]) != record:
        raise ValueError(f"Artifact changed: {record['path']}")


def set_seed(seed):
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    torch.set_num_threads(4)
    torch.use_deterministic_algorithms(True)


def environment():
    peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    return {
        "python": sys.version, "executable": sys.executable,
        "platform": platform.platform(), "machine": platform.machine(),
        "torch": torch.__version__, "timm": timm.__version__, "numpy": np.__version__,
        "pillow": PIL.__version__, "onnx": onnx.__version__, "onnxruntime": ort.__version__,
        "cpuThreads": torch.get_num_threads(),
        "rssBytesNow": psutil.Process().memory_info().rss,
        "peakRssBytesWholeProcess": int(peak if sys.platform == "darwin" else peak * 1024),
        "physicalMemoryBytes": psutil.virtual_memory().total,
        "memoryScope": "Entire native Python process; not browser/tablet/model-only memory",
    }


def read_manifest(path, allowed_splits, required_splits=()):
    """Reject heldout splits in fitting input before opening any image file."""
    path = Path(path)
    manifest = json.loads(path.read_text())
    if manifest.get("schemaVersion") != 1 or not manifest.get("samples"):
        raise ValueError("Expected nonempty schemaVersion=1 manifest")
    samples = manifest["samples"]
    if any(sample["split"] not in allowed_splits for sample in samples):
        raise ValueError("Forbidden split in input manifest")
    seen, groups, hashes, counts, records = set(), {}, {}, {}, []
    for sample in samples:
        sample_id, split, group = sample["sampleId"], sample["split"], sample["groupId"]
        if sample_id in seen:
            raise ValueError(f"Duplicate sampleId: {sample_id}")
        seen.add(sample_id)
        if not group or groups.setdefault(group, split) != split:
            raise ValueError(f"groupId crosses splits: {group}")
        image_path = Path(sample["path"])
        if not image_path.is_absolute() or not image_path.is_file():
            raise ValueError(f"Missing absolute image: {image_path}")
        record = file_record(image_path)
        if hashes.setdefault(record["sha256"], split) != split:
            raise ValueError(f"Image hash crosses splits: {sample_id}")
        if sample.get("sha256") and sample["sha256"] != record["sha256"]:
            raise ValueError(f"Manifest image hash mismatch: {sample_id}")
        if any(sample["labels"].get(axis) not in {"yes", "no", "unknown"} for axis in AXES):
            raise ValueError(f"Invalid axis label: {sample_id}")
        counts[split] = counts.get(split, 0) + 1
        records.append({"sampleId": sample_id, "groupId": group, "split": split, **record})
    if any(not counts.get(split) for split in required_splits):
        raise ValueError("Missing required split")
    return manifest, samples, {
        "manifest": file_record(path), "datasetId": manifest.get("datasetId"),
        "counts": counts, "groupSplits": groups, "imageRecords": records,
        "groupDisjoint": True, "exactImageHashDisjoint": True,
    }


def bilinear_letterbox_rgb(rgb):
    height, width, channels = rgb.shape
    if channels != 3 or rgb.dtype != np.uint8 or not width or not height:
        raise ValueError("Expected nonempty uint8 RGB")
    size = PREPROCESS["size"]
    scale = min(size / width, size / height)
    resized_width, resized_height = max(1, math.floor(width * scale + 0.5)), max(1, math.floor(height * scale + 0.5))
    xs = np.clip((np.arange(resized_width, dtype=np.float64) + 0.5) * width / resized_width - 0.5, 0, width - 1)
    ys = np.clip((np.arange(resized_height, dtype=np.float64) + 0.5) * height / resized_height - 0.5, 0, height - 1)
    x0, y0 = np.floor(xs).astype(np.int64), np.floor(ys).astype(np.int64)
    x1, y1 = np.minimum(width - 1, x0 + 1), np.minimum(height - 1, y0 + 1)
    fx, fy = (xs - x0)[None, :, None], (ys - y0)[:, None, None]
    top = rgb[y0[:, None], x0[None, :], :] * (1 - fx) + rgb[y0[:, None], x1[None, :], :] * fx
    bottom = rgb[y1[:, None], x0[None, :], :] * (1 - fx) + rgb[y1[:, None], x1[None, :], :] * fx
    resized = np.floor(top * (1 - fy) + bottom * fy + 0.5).astype(np.uint8)
    padded = np.full((size, size, 3), PREPROCESS["paddingValue"], dtype=np.uint8)
    left, top = (size - resized_width) // 2, (size - resized_height) // 2
    padded[top:top + resized_height, left:left + resized_width] = resized
    return padded


def normalized_chw(rgb):
    values = (rgb.astype(np.float64) / 255.0 - np.asarray(PREPROCESS["mean"], dtype=np.float64)) / np.asarray(PREPROCESS["std"], dtype=np.float64)
    return values.transpose(2, 0, 1).astype(np.float32).copy()


def rgb_views(rgb, view_count):
    if view_count not in {1, 2}:
        raise ValueError("view_count must be 1 or 2")
    height, width = rgb.shape[:2]
    if height < 1 or width < 1:
        raise ValueError("Image must be nonempty")
    views = [rgb]
    if view_count == 2:
        views.append(rgb[math.floor(height * 0.35):height, 0:width])
    return views


def image_tensor(path, view_count, augmentation=0):
    with Image.open(path) as original:
        image = ImageOps.exif_transpose(original).convert("RGB")
    if augmentation not in {0, 1, 2, 3}:
        raise ValueError("Unknown augmentation")
    if augmentation in {1, 3}:
        image = ImageOps.mirror(image)
    if augmentation in {2, 3}:
        image = ImageEnhance.Brightness(image).enhance(0.9 if augmentation == 2 else 1.1)
    return torch.from_numpy(np.stack([normalized_chw(bilinear_letterbox_rgb(view)) for view in rgb_views(np.asarray(image, dtype=np.uint8), view_count)]))


def encoder(model_name, cache_root=None):
    """Load author-pinned weights locally, with no Hub API call or lock rewrite."""
    if model_name not in MODEL_NAMES:
        raise ValueError(model_name)
    cache_root = Path(cache_root or ROOT / ".local/vision-classifiers-v1/training/cache")
    lock_path = cache_root / model_name / "weights-lock.json"
    locked = json.loads(lock_path.read_text())
    if locked["architecture"] != model_name:
        raise ValueError("Cached architecture differs")
    for record in locked["artifacts"].values():
        verify_record(record)
    card = Path(locked["artifacts"]["README.md"]["path"]).read_text()
    if not card.startswith("---") or "license: apache-2.0" not in card.split("---", 2)[1]:
        raise ValueError("Expected author model card Apache-2.0 declaration")
    config = json.loads(Path(locked["artifacts"]["config.json"]["path"]).read_text())
    model = timm.create_model(config["architecture"], pretrained=False, num_classes=config["num_classes"])
    model.load_state_dict(load_file(locked["artifacts"]["model.safetensors"]["path"], device="cpu"), strict=True)
    feature_count = model.get_classifier().in_features
    model.reset_classifier(0)
    model.eval()
    for parameter in model.parameters():
        parameter.requires_grad_(False)
    return model, feature_count, {**locked, "lockFile": file_record(lock_path), "cacheAccess": "read-only, offline"}


def make_head(feature_count, seed):
    torch.manual_seed(seed)
    return nn.Sequential(nn.Linear(feature_count, 128), nn.ReLU(), nn.Linear(128, len(AXES)))


class ImageClassifier(nn.Module):
    def __init__(self, backbone, head, feature_mean, feature_scale, view_count):
        super().__init__()
        self.encoder, self.head, self.view_count = backbone, head, view_count
        self.register_buffer("feature_mean", feature_mean)
        self.register_buffer("feature_scale", feature_scale)

    def forward(self, images):
        features = self.encoder(images).reshape(1, -1)
        return self.head((features - self.feature_mean) / self.feature_scale)


def labels_tensor(samples):
    targets = [[float(s["labels"][axis] == "yes") for axis in AXES] for s in samples]
    mask = [[float(s["labels"][axis] != "unknown") for axis in AXES] for s in samples]
    return torch.tensor(targets, dtype=torch.float32), torch.tensor(mask, dtype=torch.float32)


def sigmoid(logits):
    return 1.0 / (1.0 + np.exp(-np.clip(logits, -80, 80)))


def metrics(logits, samples, thresholds):
    scores, result = sigmoid(logits), {}
    for index, axis in enumerate(AXES):
        confusion = dict.fromkeys(["tp", "tn", "fp", "fn"], 0)
        unknown = 0
        for sample, score in zip(samples, scores[:, index]):
            truth = sample["labels"][axis]
            if truth == "unknown":
                unknown += 1
                continue
            yes = bool(score >= thresholds[axis])
            key = "tp" if truth == "yes" and yes else "fn" if truth == "yes" else "fp" if yes else "tn"
            confusion[key] += 1
        known, correct = sum(confusion.values()), confusion["tp"] + confusion["tn"]
        positives, negatives = confusion["tp"] + confusion["fn"], confusion["tn"] + confusion["fp"]
        recall = confusion["tp"] / positives if positives else None
        specificity = confusion["tn"] / negatives if negatives else None
        result[axis] = {**confusion, "known": known, "correct": correct, "accuracy": correct / known if known else None,
                        "groundTruthUnknown": unknown, "recall": recall, "sensitivity": recall, "specificity": specificity,
                        "balancedAccuracy": (recall + specificity) / 2 if recall is not None and specificity is not None else None,
                        "threshold": thresholds[axis]}
    return result


def group_metrics(logits, samples, thresholds):
    result = {}
    for group in sorted({sample["groupId"] for sample in samples}):
        indices = [i for i, sample in enumerate(samples) if sample["groupId"] == group]
        result[group] = metrics(logits[indices], [samples[i] for i in indices], thresholds)
    return result


def validation_gate(result):
    checks = {}
    for axis in ["phone_interaction", "reading_or_writing"]:
        for statistic in ["recall", "specificity"]:
            value = result[axis][statistic]
            checks[f"{axis}.{statistic}>=0.75"] = value is not None and value >= 0.75
    head_ba = result["head_down"]["balancedAccuracy"]
    checks["head_down.balancedAccuracy>=0.75"] = head_ba is not None and head_ba >= 0.75
    values = [result[axis]["balancedAccuracy"] for axis in AXES[1:]]
    mean_ba = float(np.mean(values)) if all(value is not None for value in values) else None
    checks["three_behavior_mean_balanced_accuracy>=0.80"] = mean_ba is not None and mean_ba >= 0.80
    return {"passed": all(checks.values()), "checks": checks, "threeBehaviorMeanBalancedAccuracy": mean_ba,
            "split": "validation", "note": "Predeclared research gate; not evidence of production readiness"}


def choose_thresholds(logits, samples):
    if not samples or any(s["split"] != "validation" for s in samples):
        raise ValueError("Threshold fitting requires validation samples only")
    scores, thresholds, details = sigmoid(logits), {}, {}
    for index, axis in enumerate(AXES):
        known = [i for i, s in enumerate(samples) if s["labels"][axis] != "unknown"]
        truth = np.array([samples[i]["labels"][axis] == "yes" for i in known], dtype=bool)
        if not len(truth) or bool(truth.all()) or not bool(truth.any()):
            thresholds[axis] = 0.5
            details[axis] = {"reason": "No two known classes; retain default", "selectedThreshold": 0.5}
            continue
        options = []
        for threshold in np.linspace(0.1, 0.9, 33):
            threshold = round(float(threshold), 3)
            prediction = scores[known, index] >= threshold
            balanced = (float(prediction[truth].mean()) + float((~prediction[~truth]).mean())) / 2
            options.append((balanced, -round(abs(threshold - 0.5), 12), -threshold))
        best = max(options)
        thresholds[axis] = -best[2]
        details[axis] = {"selectedThreshold": -best[2], "validationBalancedAccuracy": best[0], "searchRange": [0.1, 0.9], "step": 0.025, "tieBreak": "closest to 0.5, then lower threshold"}
    return thresholds, details


def prediction_rows(logits, samples, model_id, thresholds):
    scores = sigmoid(logits)
    return [{"modelId": model_id, "sampleId": sample["sampleId"], "split": sample["split"], "groupId": sample["groupId"],
             "labelSource": sample.get("labelSource"), "groundTruth": sample["labels"],
             "logits": {axis: float(logits[i, j]) for j, axis in enumerate(AXES)},
             "scores": {axis: float(scores[i, j]) for j, axis in enumerate(AXES)},
             "predictions": {axis: "yes" if scores[i, j] >= thresholds[axis] else "no" for j, axis in enumerate(AXES)},
             "thresholds": thresholds} for i, sample in enumerate(samples)]


def session(model_path):
    options = ort.SessionOptions()
    options.intra_op_num_threads, options.inter_op_num_threads = 4, 1
    return ort.InferenceSession(str(model_path), sess_options=options, providers=["CPUExecutionProvider"])


def export_onnx(model, destination, reference):
    destination = Path(destination)
    destination.parent.mkdir(parents=True, exist_ok=True)
    model.eval()
    torch.onnx.export(model, reference, str(destination), input_names=["images"], output_names=["logits"], opset_version=17, dynamo=False, do_constant_folding=True)
    graph = onnx.load(str(destination))
    onnx.checker.check_model(graph)
    if any(item.data_location == onnx.TensorProto.EXTERNAL for item in graph.graph.initializer):
        raise ValueError("Model must be standalone")
    with torch.inference_mode():
        expected = model(reference).numpy()
    actual = session(destination).run(["logits"], {"images": reference.numpy()})[0]
    if list(actual.shape) != [1, 4] or not np.allclose(expected, actual, atol=2e-4, rtol=2e-4):
        raise ValueError("Native/ONNX export parity failed")
    return {**file_record(destination), "opset": 17, "standalone": True,
            "inputShape": list(reference.shape), "outputShape": list(actual.shape),
            "maxAbsLogitError": float(np.abs(expected - actual).max())}
