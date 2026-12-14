"""Evaluate frozen candidates on a new source without fitting or retuning.

The output includes every declared variant and calibration. Inspected results
are development evidence for any subsequent model changes, not a reusable test.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import time

import numpy as np
import torch

from calibration import apply_factorized
from dataset import audit_image, lineage_tokens
from exposure import record_exposure
from features import BASE, read, sha, verify_unchanged, write
from train import CLASSES, Head, legacy_encoding, metrics, predictions, probability, subgroup_metrics


def assert_unseen(development, evaluation, *, diagnostic=False):
    fields = ("sampleId", "sha256", "decodedRgbSha256", "boardSha256", "groupId", "componentId")
    for field in fields:
        prior = {r[field] for r in development if r.get(field)}
        overlap = prior.intersection(r[field] for r in evaluation if r.get(field))
        if overlap:
            raise ValueError(f"Evaluation overlap on {field}: {sorted(overlap)[:3]}")
    prior_lineage = {token for row in development for token in lineage_tokens(row)}
    overlap = prior_lineage.intersection(token for row in evaluation for token in lineage_tokens(row))
    if overlap:
        raise ValueError(f"Evaluation lineage overlap: {sorted(overlap)[:3]}")
    if not diagnostic and any(r.get("exposure", {}).get("eligibleForIndependentFinalTest") is not True for r in evaluation):
        raise ValueError("Evaluation source is not declared previously unexposed")


def load_head(path):
    checkpoint = torch.load(path, map_location="cpu", weights_only=True)
    if checkpoint["classes"] != list(CLASSES):
        raise ValueError("Checkpoint class order mismatch")
    model = Head(checkpoint["inputs"], checkpoint["hidden"])
    model.load_state_dict(checkpoint["state_dict"])
    return model.eval().requires_grad_(False)


def assert_feature_compatibility(development, evaluation, dimensions):
    """A head cannot consume a same-sized cache from another image encoder.

    Old v15 caches predate the explicit pipeline field and have 7,680 columns.
    Alternative encoders must pin their complete model/preprocessing identity.
    """
    if not isinstance(dimensions, int) or isinstance(dimensions, bool) or dimensions < 1:
        raise ValueError("Invalid checkpoint feature dimensions")
    for index in (development, evaluation):
        if index.get("featureDimension") != dimensions:
            raise ValueError("Feature cache/checkpoint dimension mismatch")
    first, second = development.get("featurePipeline"), evaluation.get("featurePipeline")
    if first != second or (first is None and dimensions != 7680):
        raise ValueError("Feature pipeline identity mismatch")
    if first is not None and (not isinstance(first, dict) or not first.get("kind")
                              or not first.get("modelSha256") or not first.get("preprocessing")):
        raise ValueError("Incomplete feature pipeline identity")


def legacy_baseline(rows):
    # A-only observation mapping, not a learned concentration truth.
    result = []
    for row in rows:
        a = row["aPredictions"]
        label = 2
        if a["person_visible"] == "yes":
            if a["desk_resting"] == "yes":
                label = 0
            elif a["reading_or_writing"] == "yes" and a["phone_interaction"] == "no":
                label = 1
        result.append(np.eye(3)[label])
    return np.asarray(result)


def read_pinned(record, name):
    if not isinstance(record, dict) or not record.get("path") or not record.get("sha256"):
        raise ValueError(f"{name} is not pinned")
    path = Path(record["path"])
    content = path.read_bytes()
    if hashlib.sha256(content).hexdigest() != record["sha256"]:
        raise ValueError(f"{name} changed")
    return path, json.loads(content)


def run(args):
    start = time.monotonic()
    args.out.mkdir(parents=True, exist_ok=False)
    result = read(args.training/"result.json")
    fit = read(args.training/"pre-fit.json")
    prior_index_path, development_index = read_pinned(fit.get("featureIndex"), "Development index")
    inventory_path, inventory = read_pinned(fit.get("inventory"), "Development inventory")
    manifest, cache = read(args.manifest), read(args.cache/"index.json")
    development = inventory["samples"]
    if not development or any(not row.get("decodedRgbSha256") for row in development):
        raise ValueError("Development inventory lacks decoded RGB identities")
    assert_unseen([*development, *development_index["rows"]], manifest["samples"], diagnostic=args.diagnostic)
    if sha(args.cache/"features.npy") != cache["featuresSha256"]:
        raise ValueError("Evaluation feature cache changed")
    if sha(args.cache/"a-logits.npy") != cache["aLogitsSha256"]:
        raise ValueError("Evaluation A logits changed")
    sources = {s["sampleId"]: s for s in manifest["samples"]}
    if len(sources) != len(manifest["samples"]) or set(sources) != {r["sampleId"] for r in cache["rows"]}:
        raise ValueError("Evaluation manifest/cache ID mismatch")
    rows = []
    for row in cache["rows"]:
        source = sources[row["sampleId"]]
        if source["sha256"] != row["sha256"]:
            raise ValueError("Evaluation pixels changed")
        audit_image(source)
        if source.get("split") != "sealed-test" or source.get("study_visual_support") not in CLASSES:
            raise ValueError("Expected fixed held-out observation labels")
        rows.append({**row, "componentId": source["componentId"], "review": source})
    frozen_paths = [args.training/"result.json", args.training/"pre-fit.json", args.manifest,
                    prior_index_path, inventory_path,
                    args.cache/"index.json", args.cache/"features.npy", args.cache/"a-logits.npy",
                    Path(__file__), Path(__file__).with_name("train.py"), Path(__file__).with_name("calibration.py"),
                    Path(__file__).with_name("dataset.py"), Path(__file__).with_name("exposure.py")]
    for value in result["variants"].values():
        path = Path(value["checkpoint"])
        if sha(path) != value["checkpointSha256"]:
            raise ValueError("Frozen candidate checkpoint changed")
        frozen_paths.append(path)
    frozen = {str(path): sha(path) for path in frozen_paths}
    frozen[str(prior_index_path)] = fit["featureIndex"]["sha256"]
    frozen[str(inventory_path)] = fit["inventory"]["sha256"]
    verify_unchanged(frozen)
    write(args.out/"before-inference.json", {"sources": frozen, "candidateSelection": result["selectedVariant"],
          "retuningAllowed": False, "evaluationSampleIds": [r["sampleId"] for r in rows],
          "comparisonPolicy": "All declared candidates/calibrations plus A-only mapping; no post-test winner selection"})
    b = load_head(result["variants"]["b"]["checkpoint"])
    dimensions = b.mean.numel()
    assert_feature_compatibility(development_index, cache, dimensions)
    x = torch.from_numpy(np.load(args.cache/"features.npy", allow_pickle=False))
    if x.shape != (len(rows), dimensions) or not torch.isfinite(x).all():
        raise ValueError("Invalid evaluation features")
    exposure = record_exposure(BASE/"evaluation/exposure.sqlite3", manifest["samples"],
        diagnostic=args.diagnostic,
        provenance={"sources": frozen, "output": str(args.out.resolve()),
                    "candidateSelection": result["selectedVariant"]})
    write(args.out/"exposure.json", exposure)
    with torch.inference_mode():
        logits = {"b": b(x)}
        if "a+b" in result["variants"]:
            fusion = load_head(result["variants"]["a+b"]["checkpoint"])
            logits["a+b"] = fusion(torch.cat((torch.softmax(logits["b"], 1), legacy_encoding(rows)), dim=1))
    # Prediction is finished before labels are used for scoring.
    candidates = {"a-only": (legacy_baseline(rows), .5)}
    for variant, value in result["variants"].items():
        raw = probability(logits[variant])
        for method, correction in value["calibrationComparisons"].items():
            if method == "identity":
                p = raw
            elif method == "joint-temperature":
                p = probability(logits[variant], correction["calibration"]["temperature"])
            elif method == "factorized":
                p = apply_factorized(raw, correction["calibration"])
            else:
                raise ValueError(f"Unknown frozen correction: {method}")
            candidates[f"{variant}/{method}"] = (p, correction["threshold"])
    truth = np.array([CLASSES.index(sources[r["sampleId"]]["study_visual_support"]) for r in rows])
    reports, detail = {}, []
    for name, (p, threshold) in candidates.items():
        pred = predictions(p, threshold)
        reports[name] = {"metrics": metrics(p, truth, threshold), "threshold": threshold,
                         "subgroups": subgroup_metrics(p, truth, rows, threshold)}
        if name == "a-only":
            reports[name]["probabilityInterpretation"] = "Deterministic label mapping, not calibrated probabilities; Brier/ECE not comparable"
            for m in [reports[name]["metrics"], *(v["metrics"] for v in reports[name]["subgroups"].values())]:
                for key in ("knownBinaryBrier", "knownBinaryEce10", "knownProbabilityBrier", "multiclassBrier"):
                    m[key] = None
        for i, row in enumerate(rows):
            detail.append({"sampleId": row["sampleId"], "path": row["path"], "variant": name,
                           "truth": CLASSES[truth[i]], "prediction": CLASSES[pred[i]], "probabilities": p[i].tolist(),
                           "q": None if pred[i] == 2 else float(p[i, 1]/p[i, :2].sum()),
                           "aPredictions": row["aPredictions"], "review": row["review"]})
    verify_unchanged(frozen)
    verify_unchanged(read(args.cache/"before.json")["sources"])
    write(args.out/"predictions.json", {"classOrder": list(CLASSES), "rows": detail})
    report = {"completedAtUtc": datetime.now(timezone.utc).isoformat(), "samples": len(rows),
              "groups": len({r["componentId"] for r in rows}), "methods": reports,
              "frozenInputsUnchanged": True, "existingModelSourcesUnchanged": True,
              "operationalReady": False, "seconds": time.monotonic()-start,
              "exposure": exposure,
              "limitations": manifest.get("limitations", []),
              "testUse": ("Previously inspected source: development diagnostic only; no independent-test claim."
                          if args.diagnostic else
                          "First inference of these candidates; future tuning makes this a development diagnostic.")}
    write(args.out/"result.json", report)
    print({k: v for k, v in report.items() if k != "methods"})


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--training", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--diagnostic", action="store_true", help="Label previously inspected test sources as development diagnostics")
    args = parser.parse_args()
    torch.set_num_threads(1)
    torch.set_num_interop_threads(1)
    run(args)
