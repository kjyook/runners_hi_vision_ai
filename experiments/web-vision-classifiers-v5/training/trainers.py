"""Eight bounded cached heads and two bounded tail runs; no heldout inputs."""

import copy
import json
import os
import signal
import time

import torch
from torch import nn

from contract import CONFIG, record
from model import assert_immutable, compare, configure_tail, from_prefix, immutable_snapshot, state_fingerprint, tensor_records
from objectives import coefficient_record, coefficients, loss, validation_losses
from shared import core


class Journal:
    def __init__(self, path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.path, self.rows, self.stream = path, [], path.open("x")

    def append(self, row):
        self.rows.append(row)
        self.stream.write(json.dumps(row, allow_nan=False) + "\n")
        self.stream.flush()

    def close(self):
        self.stream.flush()
        os.fsync(self.stream.fileno())
        self.stream.close()


def train_head(features, samples, val_features, validation, config, history_path):
    if any(row["split"] != "train" for row in samples) or any(row["split"] != "validation" for row in validation):
        raise ValueError("Head fitting requires train and new validation roles")
    targets, mask = core.labels_tensor(samples)
    val_targets, val_mask = core.labels_tensor(validation)
    fixed, val_fixed = coefficients(targets, mask), coefficients(val_targets, val_mask)
    core.set_seed(config["seed"])
    head = core.make_head(features.shape[1], config["seed"])
    initial = state_fingerprint(head)
    optimizer = torch.optim.AdamW(head.parameters(), lr=config["learningRate"], weight_decay=CONFIG["head"]["weightDecay"])
    journal = Journal(history_path)
    best_loss, best_epoch, best_state, stale = float("inf"), None, None, 0
    started = time.perf_counter()
    try:
        for epoch in range(1, CONFIG["head"]["maxEpochs"] + 1):
            epoch_started = time.perf_counter()
            head.train()
            optimizer.zero_grad(set_to_none=True)
            value = loss(head(features), targets, mask, config["loss"], fixed)
            if not torch.isfinite(value):
                raise ValueError("Nonfinite head training loss")
            value.backward()
            norm = nn.utils.clip_grad_norm_(head.parameters(), CONFIG["head"]["gradientClip"], error_if_nonfinite=True)
            optimizer.step()
            head.eval()
            with torch.no_grad():
                losses = validation_losses(head(val_features), val_targets, val_mask, val_fixed)
            chosen = losses["balancedBCE"] < best_loss - CONFIG["checkpointMinimumDelta"]
            if chosen:
                best_loss, best_epoch, best_state, stale = losses["balancedBCE"], epoch, copy.deepcopy(head.state_dict()), 0
            else:
                stale += 1
            journal.append({"epoch": epoch, "trainingLoss": float(value.detach()), **losses,
                            "checkpointSelected": chosen, "maxPreClipGradientNorm": float(norm),
                            "elapsedSeconds": time.perf_counter() - epoch_started})
            if stale >= CONFIG["head"]["patience"]:
                break
    finally:
        journal.close()
    if best_state is None:
        raise ValueError("No finite head checkpoint")
    head.load_state_dict(best_state, strict=True)
    return head.eval(), {**config, **CONFIG["head"], "optimizer": "AdamW", "initialStateFingerprint": initial,
                         "batchSize": len(samples), "bestEpoch": best_epoch, "epochsRun": len(journal.rows),
                         "bestValidationLoss": best_loss, "elapsedSeconds": time.perf_counter() - started,
                         "elapsedScope": "optimization/checkpoint loop; excludes feature extraction, initialization and export",
                         "history": journal.rows, "historyArtifact": record(history_path),
                         "stopReason": "early_stopping" if stale >= CONFIG["head"]["patience"] else "max_epochs",
                         "trainOnlyLossCoefficients": coefficient_record(fixed),
                         "validationLossDefinition": CONFIG["validationLoss"],
                         "checkpointMinimumDelta": CONFIG["checkpointMinimumDelta"],
                         "unknownGroundTruthMasked": True, "environmentAfter": core.environment()}


def tail_optimizer(model, config):
    groups = [{"params": [value for name, value in model.named_parameters()
                          if value.requires_grad and name.startswith(prefix)], "lr": rate}
              for prefix, rate in [("encoder.", config["tailLearningRate"]), ("head.", config["headLearningRate"])]]
    return torch.optim.AdamW(groups, weight_decay=CONFIG["tail"]["weightDecay"])


def gradient_smoke(model, prefix, samples, fixed, kind, tail_config):
    smoke = copy.deepcopy(model)
    names = configure_tail(smoke)
    immutable = immutable_snapshot(smoke)
    before = {name: value.detach().clone() for name, value in smoke.named_parameters() if value.requires_grad}
    targets, mask = core.labels_tensor(samples)
    optimizer = tail_optimizer(smoke, tail_config)
    optimizer.zero_grad(set_to_none=True)
    value = loss(from_prefix(smoke, prefix), targets, mask, kind, fixed)
    value.backward()
    gradients = {name: {"present": value.grad is not None,
                        "finite": bool(torch.isfinite(value.grad).all()) if value.grad is not None else False,
                        "nonzero": bool(value.grad.abs().max() > 0) if value.grad is not None else False}
                 for name, value in smoke.named_parameters() if value.requires_grad}
    if not torch.isfinite(value) or not all(row["present"] and row["finite"] for row in gradients.values()):
        raise ValueError("Missing/nonfinite gradient smoke")
    if any(value.grad is not None for value in smoke.parameters() if not value.requires_grad):
        raise ValueError("Gradient reached frozen parameter")
    nn.utils.clip_grad_norm_([value for value in smoke.parameters() if value.requires_grad], 1, error_if_nonfinite=True)
    optimizer.step()
    assert_immutable(smoke, immutable)
    changed = [name for name, value in smoke.named_parameters() if name in before and not torch.equal(value, before[name])]
    if not any(name.startswith("encoder.") for name in changed) or not any(name.startswith("head.") for name in changed):
        raise ValueError("Smoke failed to update both trainable groups")
    return {"status": "PASS_THROWAWAY_TRAIN_ONLY_SMOKE", "sampleIds": [row["sampleId"] for row in samples],
            "trainableNames": names, "gradients": gradients, "changedNames": changed, "loss": float(value.detach()),
            "candidateMutated": False, "frozenParametersAndBuffersUnchanged": True}


class BudgetExpired(Exception):
    pass


def train_tail(initial, prefix, samples, val_prefix, validation, config, head_config, epoch_zero_logits, history_path, remaining_budget):
    started = time.perf_counter()
    budget = min(CONFIG["tail"]["hardWallBudgetSeconds"], remaining_budget)
    if budget <= 0:
        raise ValueError("Combined tail budget exhausted before required arm")
    model = copy.deepcopy(initial)
    names = configure_tail(model)
    immutable = immutable_snapshot(model)
    targets, mask = core.labels_tensor(samples)
    val_targets, val_mask = core.labels_tensor(validation)
    fixed, val_fixed = coefficients(targets, mask), coefficients(val_targets, val_mask)
    optimizer = tail_optimizer(model, config)
    with torch.no_grad():
        initial_logits = from_prefix(model, val_prefix)
        parity = compare(initial_logits, epoch_zero_logits, "selected-head to tail epoch0 all new validation")
        initial_loss = validation_losses(initial_logits, val_targets, val_mask, val_fixed)
    best_state, best_epoch, best_loss, stale = copy.deepcopy(model.state_dict()), 0, initial_loss["balancedBCE"], 0
    journal = Journal(history_path)
    journal.append({"epoch": 0, "trainingLoss": None, **initial_loss, "checkpointSelected": True})
    rng = torch.Generator().manual_seed(head_config["seed"])
    stop_reason, partial_epoch, completed, skipped = "max_epochs", None, 0, 0
    committed = (best_state, best_epoch, best_loss, completed, stale)

    def expired(signum, frame):
        raise BudgetExpired("Tail hard wall budget expired")

    old_handler = signal.signal(signal.SIGALRM, expired)
    remaining = budget - (time.perf_counter() - started)
    if remaining <= 0:
        stop_reason = "hard_wall_budget"
    else:
        signal.setitimer(signal.ITIMER_REAL, remaining)
    try:
        for epoch in range(1, CONFIG["tail"]["maxEpochs"] + 1) if remaining > 0 else []:
            begin = time.perf_counter()
            partial_epoch = {"epoch": epoch, "completedBatches": 0, "selectedForCheckpoint": False}
            total_loss, denominator, max_norm = 0.0, 0.0, 0.0
            order = torch.randperm(len(samples), generator=rng)
            for offset in range(0, len(order), CONFIG["tail"]["batchSize"]):
                indices = order[offset:offset + CONFIG["tail"]["batchSize"]]
                known = float(mask[indices].sum())
                if not known:
                    skipped += 1
                    if head_config["loss"] == "balanced":
                        denominator += len(indices)
                    continue
                optimizer.zero_grad(set_to_none=True)
                value = loss(from_prefix(model, prefix[indices]), targets[indices], mask[indices], head_config["loss"], fixed)
                if not torch.isfinite(value):
                    raise ValueError("Nonfinite tail training loss")
                value.backward()
                norm = nn.utils.clip_grad_norm_([value for value in model.parameters() if value.requires_grad], 1, error_if_nonfinite=True)
                optimizer.step()
                if any(not torch.isfinite(value).all() for value in model.parameters() if value.requires_grad):
                    raise ValueError("Nonfinite tail parameters")
                scale = len(indices) if head_config["loss"] == "balanced" else known
                total_loss += float(value.detach()) * scale
                denominator += scale
                max_norm = max(max_norm, float(norm))
                partial_epoch["completedBatches"] += 1
            assert_immutable(model, immutable)
            with torch.no_grad():
                values = validation_losses(from_prefix(model, val_prefix), val_targets, val_mask, val_fixed)
            chosen = values["balancedBCE"] < best_loss - CONFIG["checkpointMinimumDelta"]
            pending_state = copy.deepcopy(model.state_dict()) if chosen else best_state
            next_stale = 0 if chosen else stale + 1
            journal.append({"epoch": epoch, "trainingLoss": total_loss / max(1, denominator), **values,
                            "checkpointSelected": chosen, "elapsedSeconds": time.perf_counter() - begin,
                            "maxPreClipGradientNorm": max_norm, "completedBatches": partial_epoch["completedBatches"]})
            # One authoritative tuple assignment commits only a complete logged epoch.
            committed = (pending_state, epoch if chosen else best_epoch,
                         values["balancedBCE"] if chosen else best_loss, epoch, next_stale)
            best_state, best_epoch, best_loss, completed, stale = committed
            partial_epoch = None
            print(f"TAIL {config['slot']} epoch={epoch} validationBalancedBCE={values['balancedBCE']:.8f} best={best_epoch}", flush=True)
            if stale >= CONFIG["tail"]["patience"]:
                stop_reason = "early_stopping"
                break
    except BudgetExpired:
        stop_reason = "hard_wall_budget"
        best_state, best_epoch, best_loss, completed, stale = committed
        if partial_epoch and partial_epoch["epoch"] <= completed:
            partial_epoch = None
        if partial_epoch:
            journal.append({"event": "partial_epoch_discarded", **partial_epoch,
                            "reason": "hard_wall_budget", "checkpointSelected": False})
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        signal.signal(signal.SIGALRM, old_handler)
        journal.close()
    model.load_state_dict(best_state, strict=True)
    assert_immutable(model, immutable)
    elapsed = time.perf_counter() - started
    completed_history = [row for row in journal.rows if "event" not in row and row["epoch"] <= completed]
    return model.eval(), {**CONFIG["tail"], **config, "seed": head_config["seed"], "loss": head_config["loss"],
                         "augmentations": head_config["augmentations"], "optimizer": "AdamW",
                         "warmStartStateFingerprint": state_fingerprint(initial), "bestEpoch": best_epoch,
                         "bestValidationLoss": best_loss, "epochsRun": completed, "history": completed_history,
                         "rawHistoryEvents": journal.rows,
                         "historyArtifact": record(history_path), "epochZeroParity": parity, "stopReason": stop_reason,
                         "partialEpoch": partial_epoch, "elapsedSeconds": elapsed, "allocatedBudgetSeconds": budget,
                         "deadlineOvershootSeconds": max(0, elapsed - budget), "trainableNames": names,
                         "noFineTuningValidationImprovement": best_epoch == 0,
                         "skippedAllUnknownBatches": skipped, "trainOnlyLossCoefficients": coefficient_record(fixed),
                         "frozenParametersAndBuffersUnchanged": True, "immutableTensorRecords": tensor_records(immutable),
                         "validationLossDefinition": CONFIG["validationLoss"], "environmentAfter": core.environment()}
