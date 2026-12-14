"""Read-only v15 feature extraction for independent focus classifier research.

No existing source, checkpoint, preprocessing, decision policy, or ONNX is edited.
The resulting cache is development data, not an independent final evaluation.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import sys
import time

import numpy as np
import onnxruntime as ort
import torch

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[2]
BASE = ROOT / ".local/focus-observation-v1"
LEGACY = ROOT / ".local/vision-classifiers-v15"


def sha(path: Path | str) -> str:
    h = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def read(path):
    return json.loads(Path(path).read_text())


def write(path, value):
    with Path(path).open("x") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2, allow_nan=False)


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def load_legacy():
    """Load an independent in-memory, frozen copy and record every torch load."""
    loaded = {}
    original_load = torch.load

    def tracked_load(path, *args, **kwargs):
        if isinstance(path, (str, Path)):
            p = Path(path).resolve()
            loaded[str(p)] = sha(p)
        return original_load(path, *args, **kwargs)

    torch.load = tracked_load
    previous_common = sys.modules.get("common")
    try:
        common = module("focus_legacy_common", ROOT / "experiments/web-vision-classifiers-v15/common.py")
        sys.modules["common"] = common
        legacy_model = module("focus_legacy_model", ROOT / "experiments/web-vision-classifiers-v15/model.py")
        checkpoint = tracked_load(LEGACY / "training/run1/v15-selected.pt", map_location="cpu", weights_only=True)
        sizes = checkpoint["headInputs"]
        model = legacy_model.Comparison(sizes["phone"], sizes["reading"])
        model.load_state_dict(checkpoint["state_dict"])
        model.eval().requires_grad_(False)
    finally:
        torch.load = original_load
        if previous_common is None:
            sys.modules.pop("common", None)
        else:
            sys.modules["common"] = previous_common
    return model, common, loaded


def state_hash(model):
    h = hashlib.sha256()
    for key, value in sorted(model.state_dict().items()):
        h.update(key.encode())
        h.update(value.detach().cpu().numpy().tobytes())
    return h.hexdigest()


def collect_samples(manifests):
    samples, seen_ids, seen_shas = [], set(), set()
    for path in manifests:
        for row in read(path)["samples"]:
            sid = row["sampleId"]
            if sid in seen_ids or row["sha256"] in seen_shas:
                raise ValueError(f"Duplicate sample or SHA: {sid}")
            if sha(row["path"]) != row["sha256"]:
                raise ValueError(f"Image checksum mismatch: {sid}")
            seen_ids.add(sid)
            seen_shas.add(row["sha256"])
            samples.append(row)
    return samples


def parity_indices(samples, minimum=48):
    selected, seen = [], set()
    order = sorted(range(len(samples)), key=lambda i: hashlib.sha256(samples[i]["sampleId"].encode()).hexdigest())
    for i in order:
        scenario = samples[i].get("scenario", "unspecified")
        if scenario not in seen:
            seen.add(scenario)
            selected.append(i)
    for i in order:
        if len(selected) >= minimum:
            break
        if i not in selected:
            selected.append(i)
    return sorted(selected)


def source_snapshot():
    paths = []
    for folder in (ROOT / "experiments").glob("web-vision-classifiers-v*"):
        paths.extend(p for p in folder.rglob("*") if p.is_file() and p.suffix in {".py", ".mjs", ".js"})
    paths.extend((ROOT / ".local").glob("vision-classifiers-v*/training/**/selection.json"))
    paths.append(LEGACY / "training/run1/v15-selected.onnx")
    return {str(p.resolve()): sha(p) for p in sorted(set(paths))}


def verify_unchanged(snapshot):
    changed = [p for p, expected in snapshot.items() if not Path(p).is_file() or sha(p) != expected]
    if changed:
        raise RuntimeError(f"Frozen dependency changed: {changed}")


def run(out, manifests, batch_size=16, parity_count=48):
    out = Path(out)
    out.mkdir(parents=True, exist_ok=False)
    started = time.monotonic()
    before = source_snapshot()
    samples = collect_samples(manifests)
    exposure = ("New held-out synthetic source; feature extraction alone is not a final evaluation."
                if samples and all(s.get("exposure", {}).get("eligibleForIndependentFinalTest") is True for s in samples)
                else "Source exposure must be checked in manifests; default v15 sources were previously exposed to A.")
    model, common, loaded = load_legacy()
    before.update(loaded)
    frozen_state = state_hash(model)
    selection = common.read(LEGACY / "training/run1/selection.json")
    policies = common.policies()
    write(out / "before.json", {"sources": before, "stateHash": frozen_state,
          "extractorSha256": sha(__file__), "manifests": {str(p): sha(p) for p in manifests},
          "samples": len(samples), "finalTest": False, "exposure": exposure})
    xs, logits, rows = [], [], []
    parity_set = set(parity_indices(samples, parity_count))
    parity = []
    options = ort.SessionOptions()
    options.intra_op_num_threads = torch.get_num_threads()
    options.inter_op_num_threads = 1
    session = ort.InferenceSession(str(LEGACY / "training/run1/v15-selected.onnx"),
                                   sess_options=options, providers=["CPUExecutionProvider"])
    for start in range(0, len(samples), batch_size):
        batch = samples[start:start + batch_size]
        full = torch.stack([common.tensor(s, "full") for s in batch])
        roi = torch.stack([common.tensor(s, "roi") for s in batch])
        with torch.inference_mode():
            x, prior = model.prior.feature_outputs(full, roi)
            p = torch.cat((prior, model.phone(x), model.reading(x)), dim=1).numpy().copy()
        x = x.numpy().copy()
        if x.shape != (len(batch), 7680) or p.shape != (len(batch), 68) or not np.isfinite(x).all() or not np.isfinite(p).all():
            raise ValueError("Invalid feature/logit dimensions or non-finite output")
        xs.append(x)
        logits.append(p)
        for local, s in enumerate(batch):
            index = start + local
            pred = common.decisions(p[local], selection, *policies)["v15-spatial-repair"]
            rows.append({"index": index, "sampleId": s["sampleId"], "sha256": s["sha256"], "path": s["path"],
                         "groupId": s["groupId"], "boardSha256": s.get("boardSha256"), "scenario": s.get("scenario"),
                         "previousSplit": s["split"], "aPredictions": pred,
                         "fullInputSha256": hashlib.sha256(full[local].numpy().tobytes()).hexdigest(),
                         "roiInputSha256": hashlib.sha256(roi[local].numpy().tobytes()).hexdigest()})
            if index in parity_set:
                q = session.run(["logits"], {"images": full[local:local+1].numpy(), "details": roi[local:local+1].numpy()})[0][0]
                actual = common.decisions(q, selection, *policies)["v15-spatial-repair"]
                error = float(np.abs(q - p[local]).max())
                if not np.allclose(q, p[local], atol=.001, rtol=.001) or pred != actual:
                    raise RuntimeError(f"Original ONNX parity failed for {s['sampleId']}: {error}")
                parity.append({"sampleId": s["sampleId"], "maxAbsoluteError": error, "allFiveDecisionsEqual": True})
        if start % 128 == 0 or start + batch_size >= len(samples):
            print(json.dumps({"extracted": len(rows), "total": len(samples), "seconds": round(time.monotonic()-started, 2)}), flush=True)
    verify_unchanged(before)
    if frozen_state != state_hash(model):
        raise RuntimeError("In-memory legacy parameters/buffers changed")
    np.save(out / "features.npy", np.concatenate(xs).astype(np.float32))
    np.save(out / "a-logits.npy", np.concatenate(logits).astype(np.float32))
    write(out / "index.json", {"schemaVersion": 1, "rows": rows, "featureDimension": 7680, "aLogitDimension": 68,
                               "featuresSha256": sha(out / "features.npy"), "aLogitsSha256": sha(out / "a-logits.npy")})
    summary = {"completedAtUtc": datetime.now(timezone.utc).isoformat(), "samples": len(rows),
               "sourceHashesUnchanged": True, "modelStateUnchanged": True, "sourceCount": len(before),
               "parity": parity, "atol": .001, "rtol": .001, "maxAbsoluteError": max(r["maxAbsoluteError"] for r in parity),
               "seconds": time.monotonic()-started, "finalTest": False, "device": "cpu", "torchThreads": torch.get_num_threads(),
               "limitations": [exposure,
                               "No new classifier fitted or operational performance established."]}
    write(out / "summary.json", summary)
    print(json.dumps({k: v for k,v in summary.items() if k != "parity"}), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, default=BASE / "features/v1")
    parser.add_argument("--manifests", nargs="+", type=Path, default=[LEGACY / "dataset/trainval.json", LEGACY / "dataset/fresh-test.json"])
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--parity-count", type=int, default=48)
    parser.add_argument("--threads", type=int, default=1)
    args = parser.parse_args()
    if args.batch_size < 1 or args.parity_count < 32 or args.threads < 1:
        parser.error("batch-size/threads must be positive and parity-count must be at least 32")
    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    run(args.out, args.manifests, args.batch_size, args.parity_count)
