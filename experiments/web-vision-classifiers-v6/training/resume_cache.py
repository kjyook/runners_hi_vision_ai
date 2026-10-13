"""Reauthenticate every run1 prefix against the same fitting-only input tensors."""

import hashlib
import json
import time

import numpy as np
import torch

from cache import decoded_rgb_evidence
from contract import record, save_json
from model import compare, prefix_features
from shared import core


def verify_prefix_arrays(values, ids, expanded, rows):
    if values.dtype != np.float32 or values.shape != (len(expanded), 192, 7, 7) or not np.isfinite(values).all():
        raise ValueError("Authenticated prefix shape/dtype/finiteness differs")
    if list(ids) != [row["sampleId"] for row in expanded] or len(rows) != len(expanded):
        raise ValueError("Prefix sample order/count differs")
    expected = [(row["sampleId"], row["split"], augmentation, row["sha256"])
                for row, augmentation in expanded_with_augmentations(expanded)]
    actual = [(row["sampleId"], row["split"], row["augmentation"], row["imageSha256"]) for row in rows]
    if actual != expected:
        raise ValueError("Prefix identity/split/augmentation order differs")


def expanded_with_augmentations(expanded):
    if not expanded:
        return []
    variants = 4 if expanded[0]["split"] == "train" else 1
    if len(expanded) % variants:
        raise ValueError("Invalid augmentation expansion")
    originals = len(expanded) // variants
    return [(row, index // originals) for index, row in enumerate(expanded)]


def authenticate_cache(model, samples, seal, records, output, stop):
    started = time.perf_counter()
    previous = json.loads(open(records["cacheEvidence"]["path"]).read())
    if previous["cache"] != records["cache"] or not previous["encoderUnchanged"] or not previous["cacheRoundTripExact"]:
        raise ValueError("Run1 cache provenance differs")
    rgb = decoded_rgb_evidence(samples, seal["excludedIdentities"])
    if rgb != json.loads(open(records["decodedRgb"]["path"]).read()):
        raise ValueError("Current fitting pixels differ from run1")
    save_json(output / "decoded-rgb-evidence.json", rgb)
    arrays, expanded_sets, inputs, input_rows, probes = {}, {}, [], [], []
    with np.load(records["cache"]["path"], allow_pickle=False) as archive:
        for split in ["train", "validation"]:
            selected = [row for row in samples if row["split"] == split]
            expanded = selected * (4 if split == "train" else 1)
            rows = [row for row in previous["inputRows"] if row["split"] == split]
            values, ids = archive[f"{split}_prefix"], archive[f"{split}_sample_ids"]
            verify_prefix_arrays(values, ids, expanded, rows)
            arrays[split] = torch.from_numpy(values.copy())
            expanded_sets[split] = expanded
            probe_indices = {0, len(selected) // 2, len(selected) - 1, len(expanded) - 1}
            for index, ((row, augmentation), previous_row) in enumerate(zip(expanded_with_augmentations(expanded), rows)):
                stop.guard()
                image = core.image_tensor(row["path"], 1, augmentation)
                digest = hashlib.sha256(image.numpy().tobytes()).hexdigest()
                if digest != previous_row["inputSha256"]:
                    raise ValueError("Resumed fitting input SHA differs from run1 cache")
                input_rows.append({**previous_row, "authenticatedForResume": True})
                if index in probe_indices:
                    with torch.no_grad():
                        probe = compare(arrays[split][index:index + 1], prefix_features(model.encoder, image),
                                        "warmstart model prefix versus authenticated run1 cache", 1e-5, 1e-5)
                    probes.append({"sampleId": row["sampleId"], "augmentation": augmentation, "split": split, **probe})
                if split == "validation":
                    inputs.append(image.numpy())
    evidence = {"sourceCache": records["cache"], "sourceEvidence": records["cacheEvidence"],
                "reusedTrainingRows": len(expanded_sets["train"]), "reusedSameValidationRows": len(expanded_sets["validation"]),
                "newlyExtractedPrefixRows": 0, "fullPretrainedFeatureCacheUsedForT0": False,
                "allInputHashesAuthenticated": True, "inputRows": input_rows, "prefixProbes": probes,
                "elapsedSeconds": time.perf_counter() - started, "heldoutManifestRead": False}
    save_json(output / "cache-evidence.json", evidence)
    return arrays, expanded_sets, np.stack(inputs), evidence
