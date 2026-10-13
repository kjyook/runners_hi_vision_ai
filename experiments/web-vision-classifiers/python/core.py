"""Isolated research helpers. None of these models is a product contract."""

from __future__ import annotations

import hashlib
import json
import math
import os
import platform
import random
import resource
import sys
import time
from pathlib import Path

# Keep optional Hub transfer metadata in this isolated research cache. Model
# artifacts themselves always receive an explicit cache_dir below.
_RESEARCH_CACHE = Path(__file__).resolve().parents[3] / ".local/vision-classifiers-v1/training/cache"
os.environ.setdefault("HF_XET_CACHE", str(_RESEARCH_CACHE / "xet"))
os.environ.setdefault("HF_HUB_DISABLE_XET", "1")
os.environ.setdefault("HF_HUB_DISABLE_TELEMETRY", "1")
os.environ.setdefault("HF_HUB_DISABLE_IMPLICIT_TOKEN", "1")

import numpy as np
import onnx
import onnxruntime as ort
import PIL
import psutil
import torch
import torchvision
import timm
from PIL import Image, ImageEnhance, ImageOps
from huggingface_hub import HfApi, hf_hub_download
from safetensors.torch import load_file
from torch import nn

AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
PREPROCESS = {
    "size": 224,
    "paddingValue": 114,
    "mean": [0.485, 0.456, 0.406],
    "std": [0.229, 0.224, 0.225],
    "resize": "letterbox",
    "interpolation": "bilinear",
    "resizeRounding": "floor(x+0.5)",
    "paddingAlignment": "center with floor(left/top)",
    "bilinearSampling": "half-pixel, clamp edges, float64 accumulation, floor(v+0.5) Uint8",
}
SUPPORTED_SPLITS = {"train", "validation", "evaluation", "external-human", "external-synthetic"}
MODEL_NAMES = ["mobilenetv3_small_100", "efficientnet_b0"]
MODEL_REPOS = {
    "mobilenetv3_small_100": "timm/mobilenetv3_small_100.lamb_in1k",
    "efficientnet_b0": "timm/efficientnet_b0.ra_in1k",
}


def save_json(path: Path, value) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n")


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as file:
        for chunk in iter(lambda: file.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def file_record(path: Path) -> dict:
    return {"path": str(path.resolve()), "bytes": path.stat().st_size, "sha256": sha256(path)}


def set_seed(seed: int) -> None:
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    torch.set_num_threads(4)
    torch.use_deterministic_algorithms(True)


def environment() -> dict:
    # Darwin ru_maxrss is bytes; Linux reports KiB. This is this entire Python
    # process's peak RSS, not student-browser or GPU-memory consumption.
    peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    return {
        "python": sys.version,
        "executable": sys.executable,
        "platform": platform.platform(),
        "machine": platform.machine(),
        "processor": platform.processor(),
        "torch": torch.__version__,
        "torchvision": torchvision.__version__,
        "timm": timm.__version__,
        "numpy": np.__version__,
        "pillow": PIL.__version__,
        "onnx": onnx.__version__,
        "onnxruntime": ort.__version__,
        "cpuThreads": torch.get_num_threads(),
        "mpsAvailable": torch.backends.mps.is_available(),
        "rssBytesNow": psutil.Process(os.getpid()).memory_info().rss,
        "peakRssBytesWholeProcess": int(peak if sys.platform == "darwin" else peak * 1024),
        "physicalMemoryBytes": psutil.virtual_memory().total,
    }


def read_manifest(path: Path) -> tuple[dict, list[dict], dict]:
    manifest = json.loads(path.read_text())
    if manifest.get("schemaVersion") != 1:
        raise ValueError("Expected dataset schemaVersion=1")
    samples = manifest["samples"]
    if not samples:
        raise ValueError("No samples")
    seen_ids, group_splits, hash_splits = set(), {}, {}
    counts = {}
    records = []
    for sample in samples:
        sample_id, split, group = sample["sampleId"], sample["split"], sample["groupId"]
        if sample_id in seen_ids:
            raise ValueError(f"Duplicate sampleId: {sample_id}")
        seen_ids.add(sample_id)
        if split not in SUPPORTED_SPLITS:
            raise ValueError(f"Unsupported split: {split}")
        if not group or group_splits.setdefault(group, split) != split:
            raise ValueError(f"groupId crosses splits: {group}")
        image_path = Path(sample["path"])
        if not image_path.is_absolute() or not image_path.is_file():
            raise ValueError(f"Missing absolute image path: {image_path}")
        digest = sha256(image_path)
        if hash_splits.setdefault(digest, split) != split:
            raise ValueError(f"Exact image duplicate crosses splits: {sample_id}")
        for axis in AXES:
            if sample["labels"][axis] not in {"yes", "no", "unknown"}:
                raise ValueError(f"Invalid label: {sample_id}/{axis}")
        counts[split] = counts.get(split, 0) + 1
        records.append({"sampleId": sample_id, "groupId": group, "split": split, **file_record(image_path)})
    for split in ["train", "validation", "evaluation"]:
        if not counts.get(split):
            raise ValueError(f"Required nonempty split: {split}")
    evidence = {
        "manifest": file_record(path),
        "datasetId": manifest.get("datasetId"),
        "counts": counts,
        "groupSplits": group_splits,
        "imageRecords": records,
        "groupDisjoint": True,
        "exactImageHashDisjoint": True,
        "semanticNearDuplicateCheck": "Parent dataset author must inspect scene groups; exact hashes alone do not establish this.",
    }
    return manifest, samples, evidence


def bilinear_letterbox_rgb(rgb: np.ndarray) -> np.ndarray:
    height, width, channels = rgb.shape
    if channels != 3 or rgb.dtype != np.uint8:
        raise ValueError("Expected uint8 RGB")
    size = PREPROCESS["size"]
    scale = min(size / width, size / height)
    resized_width = max(1, math.floor(width * scale + 0.5))
    resized_height = max(1, math.floor(height * scale + 0.5))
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


def normalized_chw(rgb: np.ndarray) -> np.ndarray:
    # JS arithmetic is float64 until assignment to Float32Array; match it here.
    values = (rgb.astype(np.float64) / 255.0 - np.asarray(PREPROCESS["mean"], dtype=np.float64)) / np.asarray(PREPROCESS["std"], dtype=np.float64)
    return values.transpose(2, 0, 1).astype(np.float32).copy()


def image_tensor(path: Path, augmentation: int = 0) -> torch.Tensor:
    with Image.open(path) as original:
        image = ImageOps.exif_transpose(original).convert("RGB")
    if augmentation in (1, 3):
        image = ImageOps.mirror(image)
    if augmentation in (2, 3):
        image = ImageEnhance.Brightness(image).enhance(0.9 if augmentation == 2 else 1.1)
    rgb = bilinear_letterbox_rgb(np.asarray(image, dtype=np.uint8))
    return torch.from_numpy(normalized_chw(rgb))


def labels_tensor(samples: list[dict]) -> tuple[torch.Tensor, torch.Tensor]:
    targets = [[float(sample["labels"][axis] == "yes") for axis in AXES] for sample in samples]
    mask = [[float(sample["labels"][axis] != "unknown") for axis in AXES] for sample in samples]
    return torch.tensor(targets, dtype=torch.float32), torch.tensor(mask, dtype=torch.float32)


def encoder(model_name: str, cache: Path) -> tuple[nn.Module, int, dict]:
    if model_name not in MODEL_REPOS:
        raise ValueError(model_name)
    repo_id = MODEL_REPOS[model_name]
    model_cache = cache.resolve() / model_name
    model_cache.mkdir(parents=True, exist_ok=True)
    lock_path = model_cache / "weights-lock.json"
    locked = None
    if lock_path.is_file():
        locked = json.loads(lock_path.read_text())
        revision = locked["revision"]
    else:
        # Resolve once, then use a commit revision for every artifact. The lock
        # is reused on subsequent invocations; no floating main is used to train.
        revision = HfApi(token=False).model_info(repo_id).sha
    artifacts = {}
    for filename in ["model.safetensors", "config.json", "README.md"]:
        if locked is not None and filename in locked.get("artifacts", {}):
            record = locked["artifacts"][filename]
            existing = Path(record["path"])
            if not existing.is_file() or file_record(existing) != record:
                raise ValueError(f"Pinned cached artifact changed: {repo_id}/{filename}")
            artifacts[filename] = record
            continue
        downloaded = Path(hf_hub_download(repo_id, filename, revision=revision, cache_dir=str(model_cache / "hf-cache"), token=False))
        artifacts[filename] = file_record(downloaded)
    config = json.loads(Path(artifacts["config.json"]["path"]).read_text())
    readme = Path(artifacts["README.md"]["path"]).read_text()
    frontmatter = readme.split("---", 2)[1] if readme.startswith("---") else ""
    if "license: apache-2.0" not in frontmatter:
        raise ValueError(f"Expected author model card with license: apache-2.0: {repo_id}")
    source = timm.create_model(config["architecture"], pretrained=False, num_classes=config["num_classes"])
    state = load_file(artifacts["model.safetensors"]["path"], device="cpu")
    source.load_state_dict(state, strict=True)
    feature_count = source.get_classifier().in_features
    source.reset_classifier(0)
    result = source.eval()
    for parameter in result.parameters():
        parameter.requires_grad_(False)
    provenance = {
        "architecture": model_name,
        "modelRepo": repo_id,
        "revision": revision,
        "license": "Apache-2.0 (author model-card declaration)",
        "artifacts": artifacts,
        "featureCount": feature_count,
        "encoderParameterCount": sum(p.numel() for p in result.parameters()),
        "removedImageNetClassifier": True,
        "checkpointLoad": "strict=True before resetting ImageNet classifier",
    }
    save_json(lock_path, provenance)
    return result, feature_count, provenance


def make_head(feature_count: int, kind: str, seed: int) -> nn.Module:
    torch.manual_seed(seed)
    if kind == "linear":
        return nn.Linear(feature_count, len(AXES))
    if kind == "mlp":
        return nn.Sequential(nn.Linear(feature_count, 128), nn.ReLU(), nn.Linear(128, len(AXES)))
    raise ValueError(kind)


class ImageClassifier(nn.Module):
    def __init__(self, feature_encoder: nn.Module, head: nn.Module, mean: torch.Tensor, scale: torch.Tensor):
        super().__init__()
        self.encoder = feature_encoder
        self.head = head
        self.register_buffer("feature_mean", mean)
        self.register_buffer("feature_scale", scale)

    def forward(self, images: torch.Tensor) -> torch.Tensor:
        features = self.encoder(images)
        return self.head((features - self.feature_mean) / self.feature_scale)


def extract_features(feature_encoder: nn.Module, samples: list[dict], variants=(0,)) -> tuple[torch.Tensor, list[dict], list[dict]]:
    values, repeated_samples, timing_rows = [], [], []
    with torch.inference_mode():
        for augmentation in variants:
            for sample in samples:
                start = time.perf_counter()
                image = image_tensor(Path(sample["path"]), augmentation).unsqueeze(0)
                preprocessing_ms = (time.perf_counter() - start) * 1000
                start = time.perf_counter()
                values.append(feature_encoder(image).clone())
                encoding_ms = (time.perf_counter() - start) * 1000
                repeated_samples.append(sample)
                timing_rows.append({"sampleId": sample["sampleId"], "augmentation": augmentation, "preprocessMs": preprocessing_ms, "encoderMs": encoding_ms})
    return torch.cat(values), repeated_samples, timing_rows


def sigmoid(logits: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-np.clip(logits, -80, 80)))


def metrics(logits: np.ndarray, samples: list[dict], thresholds: dict[str, float]) -> dict:
    scores = sigmoid(logits)
    result = {}
    for index, axis in enumerate(AXES):
        confusion = {"tp": 0, "tn": 0, "fp": 0, "fn": 0}
        unknown = 0
        for sample, score in zip(samples, scores[:, index]):
            truth = sample["labels"][axis]
            if truth == "unknown":
                unknown += 1
                continue
            yes = bool(score >= thresholds[axis])
            key = "tp" if truth == "yes" and yes else "fn" if truth == "yes" else "fp" if yes else "tn"
            confusion[key] += 1
        known = sum(confusion.values())
        correct = confusion["tp"] + confusion["tn"]
        positive, negative = confusion["tp"] + confusion["fn"], confusion["tn"] + confusion["fp"]
        recall = confusion["tp"] / positive if positive else None
        specificity = confusion["tn"] / negative if negative else None
        result[axis] = {
            "known": known,
            "correct": correct,
            "accuracy": correct / known if known else None,
            "groundTruthUnknown": unknown,
            **confusion,
            "recall": recall,
            "specificity": specificity,
            "balancedAccuracy": (recall + specificity) / 2 if recall is not None and specificity is not None else None,
            "threshold": thresholds[axis],
        }
    return result


def choose_thresholds(logits: np.ndarray, validation_samples: list[dict]) -> tuple[dict, dict]:
    if any(sample["split"] != "validation" for sample in validation_samples):
        raise ValueError("Threshold selection accepts validation samples only")
    scores = sigmoid(logits)
    thresholds, details = {}, {}
    for index, axis in enumerate(AXES):
        known = [i for i, sample in enumerate(validation_samples) if sample["labels"][axis] != "unknown"]
        truth = np.array([validation_samples[i]["labels"][axis] == "yes" for i in known])
        if not len(truth) or bool(truth.all()) or not bool(truth.any()):
            thresholds[axis] = 0.5
            details[axis] = {"selectedThreshold": 0.5, "reason": "validation does not contain both known classes; default retained"}
            continue
        options = []
        for threshold in np.linspace(0.1, 0.9, 33):
            prediction = scores[known, index] >= threshold
            balanced = (float(prediction[truth].mean()) + float((~prediction[~truth]).mean())) / 2
            options.append((balanced, -abs(float(threshold) - 0.5), float(threshold)))
        best = max(options)
        thresholds[axis] = best[2]
        details[axis] = {"selectedThreshold": best[2], "validationBalancedAccuracy": best[0], "searchRange": [0.1, 0.9], "step": 0.025, "tieBreak": "closest to 0.5, then larger threshold"}
    return thresholds, details


def prediction_rows(logits: np.ndarray, samples: list[dict], model_id: str, phase: str, thresholds: dict) -> list[dict]:
    scores = sigmoid(logits)
    rows = []
    for sample, logit_row, score_row in zip(samples, logits, scores):
        rows.append({
            "modelId": model_id,
            "phase": phase,
            "sampleId": sample["sampleId"],
            "split": sample["split"],
            "groupId": sample["groupId"],
            "labelSource": sample["labelSource"],
            "groundTruth": sample["labels"],
            "logits": {axis: float(logit_row[i]) for i, axis in enumerate(AXES)},
            "scores": {axis: float(score_row[i]) for i, axis in enumerate(AXES)},
            "predictions": {axis: "yes" if score_row[i] >= thresholds[axis] else "no" for i, axis in enumerate(AXES)},
            "thresholds": thresholds,
        })
    return rows


def export_onnx(model: nn.Module, destination: Path, reference: torch.Tensor) -> dict:
    destination.parent.mkdir(parents=True, exist_ok=True)
    model.eval()
    # A fixed batch-1 graph at opset 17 is deliberate for the existing web runtime.
    # No Python external-data checkpoint or unsupported custom operator is shipped.
    torch.onnx.export(model, reference, str(destination), input_names=["images"], output_names=["logits"], opset_version=17, dynamo=False, do_constant_folding=True)
    graph = onnx.load(str(destination))
    onnx.checker.check_model(graph)
    if any(initializer.data_location == onnx.TensorProto.EXTERNAL for initializer in graph.graph.initializer):
        raise ValueError("Expected a standalone ONNX model")
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    options.inter_op_num_threads = 1
    session = ort.InferenceSession(str(destination), sess_options=options, providers=["CPUExecutionProvider"])
    with torch.inference_mode():
        expected = model(reference).numpy()
    actual = session.run(["logits"], {"images": reference.numpy()})[0]
    difference = float(np.max(np.abs(actual - expected)))
    if not np.allclose(actual, expected, atol=1e-4, rtol=1e-4):
        raise ValueError(f"ONNX/PyTorch smoke mismatch: {difference}")
    return {**file_record(destination), "opset": 17, "standalone": True, "maxAbsLogitError": difference, "pythonCpuProvider": session.get_providers(), "inputShape": list(reference.shape), "outputShape": list(actual.shape)}
