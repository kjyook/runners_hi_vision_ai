"""Import only authenticated v5 training rows; append new train/validation rows."""

import hashlib
import json
import time
from pathlib import Path

import numpy as np
import torch
from PIL import Image

from contract import (OLD_CACHE, OLD_CACHE_EVIDENCE, OLD_CACHE_EVIDENCE_SHA, OLD_CACHE_SHA,
                      pinned, record, save_json)
from model import compare, prefix_features, state_fingerprint, tail_features
from shared import core


def verify_cache_arrays(prefix, features, ids, rows, original_train):
    expected = [(row["sampleId"], augmentation, row["sha256"])
                for augmentation in [0, 1, 2, 3] for row in original_train]
    actual = [(row["sampleId"], row["augmentation"], row["imageSha256"]) for row in rows]
    if actual != expected or list(ids) != [key[0] for key in expected] or any(row["split"] != "train" for row in rows):
        raise ValueError("Cache training identity/augmentation/order differs")
    if prefix.shape != (len(expected), 192, 7, 7) or features.shape != (len(expected), 1280):
        raise ValueError("Cache shape differs")
    if prefix.dtype != np.float32 or features.dtype != np.float32:
        raise ValueError("Cache dtype differs")
    if not np.isfinite(prefix).all() or not np.isfinite(features).all():
        raise ValueError("Nonfinite cache")
    if any(len(row.get("inputSha256", "")) != 64 for row in rows):
        raise ValueError("Cache input hash missing")


def old_train_cache(original):
    cache_record = pinned(OLD_CACHE, OLD_CACHE_SHA)
    evidence_record = pinned(OLD_CACHE_EVIDENCE, OLD_CACHE_EVIDENCE_SHA)
    evidence = json.loads(OLD_CACHE_EVIDENCE.read_text())
    if evidence["cache"] != cache_record or not evidence["encoderUnchanged"] or not evidence["cacheRoundTripExact"]:
        raise ValueError("Old cache provenance differs")
    rows = [row for row in evidence["inputRows"] if row["split"] == "train"]
    originals = [row for row in original["samples"] if row["split"] == "train"]
    with np.load(OLD_CACHE, allow_pickle=False) as archive:
        # Never read validation arrays; the archive contains them but they are not fitting input.
        prefix, features, ids = archive["train_prefix"], archive["train_features"], archive["train_sample_ids"]
    verify_cache_arrays(prefix, features, ids, rows, originals)
    indexed = {(row["sampleId"], row["augmentation"]): (prefix[i:i + 1], features[i:i + 1], row)
               for i, row in enumerate(rows)}
    return indexed, {"cache": cache_record, "evidence": evidence_record,
                     "importedValidationRows": 0, "trainingRowsAvailable": len(rows),
                     "pinnedEncoderStateFingerprint": evidence["pinnedEncoderStateFingerprint"]}


def verify_imported_input(row, previous, input_sha):
    if (row["split"] != "train" or previous["split"] != "train"
            or row["sampleId"] != previous["sampleId"] or row["sha256"] != previous["imageSha256"]
            or input_sha != previous["inputSha256"]):
        raise ValueError("Imported cache input/image SHA or training identity differs")


def decoded_rgb_identity(image):
    """Match the dataset builder: dimensions plus decoded RGB, before EXIF input orientation."""
    rgb = image.convert("RGB")
    header = f"RGB:{rgb.width}x{rgb.height}:".encode("ascii")
    return hashlib.sha256(header + rgb.tobytes()).hexdigest(), [rgb.height, rgb.width, 3]


def decoded_rgb_evidence(samples, exclusions=()):
    seen, records = {}, []
    if exclusions and any(len(row.get("decodedRgbSha256", "")) != 64 for row in exclusions):
        raise ValueError("Every label-free excluded identity requires decoded RGB SHA")
    excluded_rgb = {row["decodedRgbSha256"] for row in exclusions}
    for row in samples:
        with Image.open(row["path"]) as source:
            digest, shape = decoded_rgb_identity(source)
        if seen.setdefault((tuple(shape), digest), row["split"]) != row["split"]:
            raise ValueError("Decoded RGB crosses train/validation")
        if digest in excluded_rgb:
            raise ValueError("Decoded RGB belongs to an excluded old validation/test identity")
        records.append({"sampleId": row["sampleId"], "split": row["split"], "shape": shape, "decodedRgbSha256": digest})
    return {"trainValidationDecodedRgbDisjoint": True, "excludedDecodedRgbDisjoint": True,
            "decodedRgbHashEncoding": "SHA256(RGB:<width>x<height>: + decoded RGB bytes before EXIF input orientation)",
            "excludedIdentityCount": len(exclusions), "excludedImagesOpened": 0, "rows": records}


def build_cache(backbone, samples, original, output):
    started, initial_state = time.perf_counter(), state_fingerprint(backbone)
    imported, reuse = {}, {}
    try:
        imported, reuse = old_train_cache(original)
        if reuse["pinnedEncoderStateFingerprint"] != initial_state:
            raise ValueError("Old cache encoder differs from current pretrained encoder")
        original_rows = {row["sampleId"]: row for row in samples if row["split"] == "train"}
        for (sample_id, augmentation), (_, _, previous) in imported.items():
            image = core.image_tensor(original_rows[sample_id]["path"], 1, augmentation)
            input_sha = hashlib.sha256(image.numpy().tobytes()).hexdigest()
            verify_imported_input(original_rows[sample_id], previous, input_sha)
        reuse["allImportedInputHashesAuthenticatedBeforeReuse"] = True
    except (ValueError, OSError, KeyError) as error:
        imported = {}
        reuse = {"cacheReuseRejected": True, "reason": f"{type(error).__name__}: {error}",
                 "fallback": "same fixed protocol re-extraction", "importedValidationRows": 0}
    prefix_sets, feature_sets, expanded_sets, input_rows, probes, validation_inputs = {}, {}, {}, [], [], []
    old_ids = [row["sampleId"] for row in original["samples"] if row["split"] == "train"]
    old_probes = {old_ids[index] for index in [0, len(old_ids) // 2, len(old_ids) - 1]}
    reused, extracted = 0, 0
    for split, variants in [("train", [0, 1, 2, 3]), ("validation", [0])]:
        selected = [row for row in samples if row["split"] == split]
        new_ids = [row["sampleId"] for row in selected if row["sampleId"] not in old_ids]
        new_probes = {new_ids[index] for index in [0, len(new_ids) // 2, len(new_ids) - 1]}
        prefixes, features, expanded = [], [], []
        with torch.no_grad():
            for augmentation in variants:
                for row in selected:
                    begin = time.perf_counter()
                    image = core.image_tensor(row["path"], 1, augmentation)
                    input_sha = hashlib.sha256(image.numpy().tobytes()).hexdigest()
                    key = (row["sampleId"], augmentation)
                    reused_row = split == "train" and key in imported
                    if reused_row:
                        old_prefix, old_features, old_row = imported[key]
                        verify_imported_input(row, old_row, input_sha)
                        prefix, feature = torch.from_numpy(old_prefix.copy()), torch.from_numpy(old_features.copy())
                        reused += 1
                    else:
                        prefix = prefix_features(backbone, image)
                        feature = tail_features(backbone, prefix)
                        extracted += 1
                    if prefix.shape != (1, 192, 7, 7) or feature.shape != (1, 1280) or not torch.isfinite(prefix).all() or not torch.isfinite(feature).all():
                        raise ValueError("Invalid generated cache tensor")
                    is_probe = row["sampleId"] in old_probes | new_probes and augmentation in {0, 3}
                    if is_probe:
                        fresh_prefix = prefix_features(backbone, image)
                        probes.append({"sampleId": row["sampleId"], "augmentation": augmentation, "reused": reused_row,
                                       "prefix": compare(prefix, fresh_prefix, "cached prefix versus full image prefix", 1e-5, 1e-5),
                                       "features": compare(feature, backbone(image), "cached features versus full encoder", 1e-5, 1e-5)})
                    if split == "validation":
                        validation_inputs.append(image.numpy())
                    prefixes.append(prefix.detach().clone())
                    features.append(feature.detach().clone())
                    expanded.append(row)
                    input_rows.append({"sampleId": row["sampleId"], "split": split, "augmentation": augmentation,
                                       "imageSha256": row["sha256"], "inputSha256": input_sha,
                                       "reusedV5TrainRow": reused_row, "elapsedMs": (time.perf_counter() - begin) * 1000})
        prefix_sets[split], feature_sets[split], expanded_sets[split] = torch.cat(prefixes), torch.cat(features), expanded
        print(f"CACHED {split} rows={len(expanded)}", flush=True)
    if initial_state != state_fingerprint(backbone):
        raise ValueError("Pinned encoder changed during cache extraction")
    cache_path = output / "prefix-and-features.npz"
    np.savez_compressed(cache_path, train_prefix=prefix_sets["train"].numpy(), validation_prefix=prefix_sets["validation"].numpy(),
                        train_features=feature_sets["train"].numpy(), validation_features=feature_sets["validation"].numpy(),
                        train_sample_ids=np.array([row["sampleId"] for row in expanded_sets["train"]]),
                        validation_sample_ids=np.array([row["sampleId"] for row in expanded_sets["validation"]]))
    with np.load(cache_path, allow_pickle=False) as saved:
        for split in ["train", "validation"]:
            if not np.array_equal(saved[f"{split}_prefix"], prefix_sets[split].numpy()) or not np.array_equal(saved[f"{split}_features"], feature_sets[split].numpy()):
                raise ValueError("Cache round-trip mismatch")
    evidence = {"cache": record(cache_path), "oldCacheReuse": reuse, "reusedTrainingRows": reused,
                "newlyExtractedRows": extracted, "importedOldValidationRows": 0,
                "pinnedEncoderStateFingerprint": initial_state, "extractionElapsedSeconds": time.perf_counter() - started,
                "prefixPayloadBytes": sum(value.numel() * value.element_size() for value in prefix_sets.values()),
                "featurePayloadBytes": sum(value.numel() * value.element_size() for value in feature_sets.values()),
                "inputRows": input_rows, "wholePathProbes": probes, "encoderUnchanged": True, "cacheRoundTripExact": True}
    save_json(output / "cache-evidence.json", evidence)
    return prefix_sets, feature_sets, expanded_sets, np.stack(validation_inputs), evidence
