"""Independent head/gaze/visibility heads over frozen image features.

Missing annotations are excluded, not converted to unknown labels. Predicted
nonvisible eyes suppress gaze; no head direction is copied into a gaze result.
"""
from __future__ import annotations

import argparse
import copy
from datetime import datetime, timezone
from pathlib import Path
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from features import BASE, read, sha, verify_unchanged, write
from train import load_data, seed_all, wilson
from geometry import load_geometry

VISIBILITY = ("visible", "occluded", "out_of_frame", "unknown")
FIELDS = {**{f"visibility.{part}": VISIBILITY for part in ("eyes", "face", "hands", "book")},
          "head.yaw": ("left", "center", "right", "unknown"),
          "head.pitch": ("up", "level", "down", "unknown"),
          "gaze": ("front", "down", "left", "right", "up", "unknown")}


def label_value(review, field):
    value = review
    for key in field.split("."):
        if not isinstance(value, dict) or key not in value:
            return None
        value = value[key]
    if value not in FIELDS[field]:
        raise ValueError(f"Unknown label in {field}: {value}")
    return value


def label_vectors(rows):
    result = {}
    for field, classes in FIELDS.items():
        values = [label_value(row["review"], field) for row in rows]
        result[field] = np.array([-1 if value is None else classes.index(value) for value in values], dtype=np.int64)
    for row in rows:
        eyes, gaze = label_value(row["review"], "visibility.eyes"), label_value(row["review"], "gaze")
        if gaze not in (None, "unknown") and eyes != "visible":
            raise ValueError(f"Gaze label with no visible eyes: {row['sampleId']}")
    return result


class FieldHead(nn.Module):
    def __init__(self, inputs, outputs, hidden=0):
        super().__init__()
        self.register_buffer("mean", torch.zeros(inputs))
        self.register_buffer("scale", torch.ones(inputs))
        self.layers = nn.Linear(inputs, outputs) if hidden == 0 else nn.Sequential(
            nn.Linear(inputs, hidden), nn.ReLU(), nn.Linear(hidden, outputs))

    def normalize_from(self, x):
        self.mean.copy_(x.mean(0))
        self.scale.copy_(x.std(0, unbiased=False).clamp_min(.1))

    def forward(self, x):
        return self.layers(((x-self.mean)/self.scale).clamp(-8, 8))


def fit(x, y, vx, vy, outputs, hidden, epochs, seed):
    if len(y) < 2 or len(vy) == 0:
        raise ValueError("Auxiliary fitting requires annotated train and selection rows")
    seed_all(seed)
    model = FieldHead(x.shape[1], outputs, hidden)
    model.normalize_from(x)
    optimizer = torch.optim.AdamW(model.parameters(), lr=.002, weight_decay=.03)
    best, state, best_epoch, history = float("inf"), None, 0, []
    for epoch in range(epochs+1):
        if epoch:
            optimizer.zero_grad()
            loss = F.cross_entropy(model(x), y)
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 2.)
            optimizer.step()
        with torch.no_grad():
            loss = float(F.cross_entropy(model(vx), vy))
        history.append({"epoch": epoch, "selectionNll": loss})
        if loss < best-1e-6:
            best, state, best_epoch = loss, copy.deepcopy(model.state_dict()), epoch
        if epoch-best_epoch >= 60:
            break
    model.load_state_dict(state)
    return model.eval().requires_grad_(False), {"hidden": hidden, "selectionNll": best,
            "selectedEpoch": best_epoch, "epochsRun": len(history)-1, "history": history,
            "loss": "unweighted cross entropy", "seed": seed}


def choose_values(probabilities, threshold, supported):
    p = np.asarray(probabilities, dtype=np.float64)
    unknown = p.shape[1]-1
    winner = p.argmax(1)
    accepted = (winner != unknown) & (p.max(1) >= threshold) & np.isin(winner, supported)
    return np.where(accepted, winner, unknown)


def field_metrics(truth, prediction, classes):
    truth, prediction = np.asarray(truth), np.asarray(prediction)
    valid = truth >= 0
    truth, prediction = truth[valid], prediction[valid]
    unknown = len(classes)-1
    known, returned = truth != unknown, prediction != unknown
    correct = (truth == prediction) & returned
    n_known, n_returned = int(known.sum()), int(returned.sum())
    true_unknown = int((~known).sum())
    rejected_unknown = int(((~known) & ~returned).sum())
    selected_known = int((known & returned).sum())
    cm = np.zeros((len(classes), len(classes)), dtype=int)
    for t, p in zip(truth, prediction):
        cm[t, p] += 1
    return {"n": len(truth), "known": n_known, "unknown": true_unknown,
            "returned": n_returned, "returnedCorrect": int(correct.sum()),
            "returnedAccuracy": None if n_returned == 0 else float(correct.sum()/n_returned),
            "returnedAccuracy95CI": wilson(int(correct.sum()), n_returned),
            "coverageOnKnown": None if n_known == 0 else selected_known/n_known,
            "unknownRecall": None if true_unknown == 0 else rejected_unknown/true_unknown,
            "unknownRecall95CI": wilson(rejected_unknown, true_unknown),
            "classes": list(classes), "confusionTruthRowsPredictionColumns": cm.tolist()}


def fit_gate(probabilities, truth, groups, classes, supported, require_unknown_support=True):
    valid = truth >= 0
    p, y, groups = probabilities[valid], truth[valid], np.asarray(groups)[valid]
    unknown = len(classes)-1
    support = {"annotatedRows": len(y), "known": int((y != unknown).sum()),
               "unknown": int((y == unknown).sum()), "groups": len(set(groups.tolist()))}
    # These are development support guards, not proof of final-test quality.
    support["unknownRecallValidated"] = support["unknown"] >= 10
    if support["known"] < 20 or (require_unknown_support and support["unknown"] < 10) or support["groups"] < 3:
        return {"threshold": 1.01, "reason": "insufficient_calibration_support", "support": support}
    confidence = np.unique(np.asarray(p, dtype=np.float64).max(1))
    choices = np.unique(np.concatenate(([0., 1.01], confidence, np.nextafter(confidence, np.inf))))
    feasible = []
    for threshold in choices:
        m = field_metrics(y, choose_values(p, threshold, supported), classes)
        unknown_ok = (not support["unknownRecallValidated"]) or m["unknownRecall"] >= .95
        if m["returnedAccuracy"] is not None and m["returnedAccuracy"] >= .90 and unknown_ok:
            feasible.append((m["coverageOnKnown"], -threshold, m))
    if not feasible:
        return {"threshold": 1.01, "reason": "calibration_quality_not_met", "support": support}
    _, negative_threshold, m = max(feasible, key=lambda x: (x[0], x[1]))
    return {"threshold": float(-negative_threshold), "reason": "calibration_gate_selected",
            "support": support, "fitMetrics": m, "warning": "Calibration fit, not independent evaluation"}


def constrain_visibility(values, head_policy="face-visible"):
    if head_policy not in ("face-visible", "face-in-frame"):
        raise ValueError("Unknown head visibility policy")
    result = {k: np.asarray(v, dtype=object).copy() for k, v in values.items()}
    face_visible = result["visibility.face"] == "visible"
    eyes_visible = result["visibility.eyes"] == "visible"
    head_supported = face_visible if head_policy == "face-visible" else np.isin(result["visibility.face"], ["visible", "occluded"])
    for field in ("head.yaw", "head.pitch"):
        # Face occlusion need not conceal head orientation. The directional head
        # must still pass its own calibrated gate; this never fills unknown.
        result[field][~head_supported] = "unknown"
    result["gaze"][~(eyes_visible & face_visible)] = "unknown"
    # Books/hands do not rewrite a learning label. They are independent facts.
    return result


def mirrored_value(field, value):
    if field in ("head.yaw", "gaze"):
        return {"left": "right", "right": "left"}.get(value, value)
    return value


def run(args):
    started = time.monotonic()
    args.out.mkdir(parents=True, exist_ok=False)
    x, _, rows = load_data(args.labels, args.inventory, args.cache)
    input_mode = getattr(args, "input_mode", "image")
    head_policy = getattr(args, "head_visibility_policy", "face-visible")
    geometry_info = None
    if input_mode != "image":
        geometry, geometry_info = load_geometry(args.geometry, rows, args.geometry_representation)
        geometry = torch.from_numpy(geometry)
        x = geometry if input_mode == "geometry" else torch.cat((x, geometry), dim=1)
    labels = label_vectors(rows)
    groups = [row["componentId"] for row in rows]
    split = {s: np.array([i for i, row in enumerate(rows) if row["split"] == s])
             for s in ("train", "model-selection", "calibration")}
    frozen = {str(p): sha(p) for p in (args.labels, args.inventory, args.cache/"index.json",
              args.cache/"features.npy", Path(__file__), Path(__file__).with_name("train.py"))}
    if geometry_info:
        frozen.update({str(p): sha(p) for p in (args.geometry, Path(__file__).with_name("geometry.py"))})
    write(args.out/"before.json", {"sources": frozen, "fieldClasses": FIELDS,
          "inputMode": input_mode, "geometry": geometry_info, "headVisibilityPolicy": head_policy,
          "sourceExposure": "Synthetic development data; per-image legacy A exposure is recorded in the pinned inventory",
          "coordinateConvention": "Image coordinates, decode without horizontal mirror; mirrored UI requires explicit mapping",
          "calibrationGateTargets": {"returnedAccuracy": .90, "unknownRecall": .95},
          "fieldSupportGuard": {"trainPerKnownClass": 5, "trainGroupsPerClass": 2,
                                  "calibrationKnown": 20, "directionCalibrationUnknown": 10, "calibrationGroups": 3},
          "visibilityGatePolicy": "Occluded/out_of_frame are known visibility classes. Sparse unknown truth is reported unvalidated; returned accuracy still includes unknown errors."})
    report, outputs, probabilities = {}, {}, {}
    for number, (field, classes) in enumerate(FIELDS.items()):
        y = labels[field]
        ids = {s: indices[y[indices] >= 0] for s, indices in split.items()}
        train, valid, cal = (ids[s] for s in split)
        counts = {s: {c: int((y[indices] == j).sum()) for j, c in enumerate(classes)} for s, indices in ids.items()}
        supported = [j for j in range(len(classes)-1) if (y[train] == j).sum() >= 5
                     and len({groups[i] for i in train if y[i] == j}) >= 2]
        if len(train) < 2 or len(valid) == 0 or not supported:
            p = np.zeros((len(rows), len(classes))); p[:, -1] = 1.
            gate = {"threshold": 1.01, "reason": "insufficient_training_support"}
            chosen = {"status": "not_trained"}
        else:
            candidates = []
            for hidden in (0, 32):
                model, info = fit(x[train], torch.from_numpy(y[train]), x[valid], torch.from_numpy(y[valid]),
                                  len(classes), hidden, args.epochs, args.seed+number)
                candidates.append((info["selectionNll"], model, info))
            _, model, chosen = min(candidates, key=lambda c: c[0])
            chosen["candidateSummaries"] = [{k: c[2][k] for k in ("hidden", "selectionNll", "selectedEpoch")} for c in candidates]
            path = args.out/(field.replace(".", "-")+".pt")
            torch.save({"state_dict": model.state_dict(), "inputs": x.shape[1], "outputs": len(classes),
                        "classes": list(classes), "field": field, "hidden": chosen["hidden"],
                        "inputMode": input_mode, "geometry": geometry_info,
                        "trainingSampleIds": [rows[i]["sampleId"] for i in train]}, path)
            chosen = {**chosen, "checkpoint": str(path), "checkpointSha256": sha(path), "status": "trained"}
            with torch.inference_mode():
                p = torch.softmax(model(x), 1).numpy()
            gate = fit_gate(p[cal], y[cal], [groups[i] for i in cal], classes, supported,
                            require_unknown_support=not field.startswith("visibility."))
        prediction = choose_values(p, gate["threshold"], supported)
        outputs[field] = np.array(classes)[prediction]
        probabilities[field] = p
        report[field] = {"counts": counts, "supportedKnownClasses": [classes[j] for j in supported],
                         "classes": list(classes), "model": chosen, "gate": gate,
                         "splitMetricsBeforeVisibilityConstraint": {s: field_metrics(y[idx], prediction[idx], classes)
                                                                   for s, idx in split.items()}}
        print(field, chosen["status"], gate["reason"], flush=True)
    constrained = constrain_visibility(outputs, head_policy)
    for field, classes in FIELDS.items():
        encoded = np.array([classes.index(value) for value in constrained[field]])
        report[field]["splitMetrics"] = {s: field_metrics(labels[field][idx], encoded[idx], classes) for s, idx in split.items()}
    write(args.out/"predictions.json", {"rows": [{"sampleId": row["sampleId"], "split": row["split"],
          "componentId": row["componentId"], "values": {f: str(constrained[f][i]) for f in FIELDS},
          "preConstraintValues": {f: str(outputs[f][i]) for f in FIELDS},
          "probabilities": {f: probabilities[f][i].tolist() for f in FIELDS},
          "truth": {f: label_value(row["review"], f) for f in FIELDS}}
          for i, row in enumerate(rows)]})
    verify_unchanged(frozen)
    verify_unchanged(read(args.cache/"before.json")["sources"])
    write(args.out/"result.json", {"completedAtUtc": datetime.now(timezone.utc).isoformat(), "fields": report,
          "inputMode": input_mode, "geometry": geometry_info, "headVisibilityPolicy": head_policy,
          "seconds": time.monotonic()-started, "existingModelSourcesUnchanged": True, "operationalReady": False,
          "limitations": ["Agent-labeled synthetic development data; not independent field evidence.",
                          "Visibility predictions can themselves be wrong; constraint correctness is not visibility accuracy.",
                          "No focus fusion benefit established by auxiliary training alone."]})


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--labels", type=Path, required=True)
    parser.add_argument("--inventory", type=Path, default=BASE/"inventory/manifest.json")
    parser.add_argument("--cache", type=Path, default=BASE/"features/v1")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--input-mode", choices=("image", "geometry", "image+geometry"), default="image")
    parser.add_argument("--geometry", type=Path)
    parser.add_argument("--geometry-representation", choices=("compact", "dense"), default="compact")
    parser.add_argument("--head-visibility-policy", choices=("face-visible", "face-in-frame"), default="face-visible")
    parser.add_argument("--epochs", type=int, default=250)
    parser.add_argument("--seed", type=int, default=20261102)
    args = parser.parse_args()
    if args.epochs < 1:
        parser.error("epochs must be positive")
    if args.input_mode != "image" and args.geometry is None:
        parser.error("--geometry is required for geometry inputs")
    torch.set_num_threads(1)
    torch.set_num_interop_threads(1)
    run(args)
