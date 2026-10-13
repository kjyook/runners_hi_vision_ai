"""Warmstarted heads and one tail; epoch0, patience and observable loop budgets."""

import copy
import json
import math
import os
import time

import torch
from torch import nn

from contract import CONFIG, now, record
from model import (assert_immutable, compare, configure_tail, from_prefix, immutable_snapshot,
                   state_fingerprint, tensor_records)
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


class BudgetExpired(Exception):
    pass


class Deadline:
    def __init__(self, seconds, clock=time.perf_counter):
        self.clock = clock
        self.start = clock()
        self.end = self.start + seconds

    def expired(self):
        return self.clock() >= self.end

    def guard(self):
        if self.expired():
            raise BudgetExpired("loop budget reached")


def phase_time(clock=time.perf_counter):
    return {"wallTime": now(), "monotonicSeconds": clock()}


def run_loop(model, step_epoch, validate, check_invariants, config, history_path, clock=time.perf_counter):
    """A partial epoch never updates best/stale; a fully evaluated epoch may overrun in-flight."""
    total_start = clock()
    initial_fingerprint = state_fingerprint(model)
    times = {"trainingStart": phase_time(clock)}
    deadline = Deadline(config["loopBudgetSeconds"], clock)
    initial_losses = validate()
    best_loss = initial_losses["balancedBCE"]
    if not math.isfinite(best_loss):
        raise ValueError("Nonfinite epoch0 loss")
    best_epoch, best_state, completed, stale = 0, copy.deepcopy(model.state_dict()), 0, 0
    journal = Journal(history_path)
    journal.append({"epoch": 0, "trainingLoss": None, **initial_losses, "checkpointSelected": True})
    epoch_zero_elapsed = clock() - deadline.start
    stop_reason, partial = "max_epochs", None
    try:
        for epoch in range(1, config["maxEpochs"] + 1):
            if deadline.expired():
                stop_reason = "time_budget"
                break
            begin = clock()
            partial = {"epoch": epoch, "completedBatches": 0, "selectedForCheckpoint": False}
            details = step_epoch(epoch, deadline, partial)
            deadline.guard()
            losses = validate()
            if not math.isfinite(losses["balancedBCE"]):
                raise ValueError("Nonfinite validation loss")
            check_invariants()
            chosen = losses["balancedBCE"] < best_loss - CONFIG["checkpointMinimumDelta"]
            if chosen:
                best_state = copy.deepcopy(model.state_dict())
                best_loss, best_epoch, stale = losses["balancedBCE"], epoch, 0
            else:
                stale += 1
            completed = epoch
            journal.append({"epoch": epoch, **details, **losses, "checkpointSelected": chosen,
                            "elapsedSeconds": clock() - begin, "completedBatches": partial["completedBatches"],
                            "completedAfterDeadline": deadline.expired()})
            partial = None
            if config.get("printEvery", 1) and (epoch % config.get("printEvery", 1) == 0 or chosen and config.get("printEvery") == 1):
                print(f"TRAIN {config['slot']} epoch={epoch} balancedBCE={losses['balancedBCE']:.8f} best={best_epoch}", flush=True)
            if deadline.expired():
                stop_reason = "time_budget"
                break
            if stale >= config["patience"]:
                stop_reason = "early_stop"
                break
    except BudgetExpired:
        stop_reason = "time_budget"
        if partial:
            journal.append({"event": "partial_epoch_discarded", **partial, "checkpointSelected": False})
    finally:
        times["loopEnd"] = phase_time(clock)
        journal.close()
    model.load_state_dict(best_state, strict=True)
    times["bestCheckpointRestored"] = phase_time(clock)
    check_invariants()
    times["invariantsChecked"] = phase_time(clock)
    loop_elapsed = times["loopEnd"]["monotonicSeconds"] - deadline.start
    return {"initialStateFingerprint": initial_fingerprint, "bestStateFingerprint": state_fingerprint(model),
            "bestEpoch": best_epoch, "bestValidationLoss": best_loss, "epochsRun": completed,
            "history": [row for row in journal.rows if "event" not in row], "rawHistoryEvents": journal.rows,
            "historyArtifact": record(history_path), "stopReason": stop_reason, "partialEpoch": partial,
            "patienceCounter": stale, "phaseTimes": times, "loopElapsedSeconds": loop_elapsed,
            "setupBeforeLoopSeconds": deadline.start - total_start,
            "epochZeroSecondsIncludedInLoopBudget": epoch_zero_elapsed,
            "restoreAndInvariantSeconds": times["invariantsChecked"]["monotonicSeconds"] - times["loopEnd"]["monotonicSeconds"],
            "elapsedSeconds": clock() - total_start, "loopBudgetSeconds": config["loopBudgetSeconds"],
            "deadlineOvershootSeconds": max(0, loop_elapsed - config["loopBudgetSeconds"]),
            "budgetReached": stop_reason == "time_budget", "strictWholeProcessDeadlinePromised": False,
            "checkpointMinimumDelta": CONFIG["checkpointMinimumDelta"], "epochZeroEligible": True,
            "noWarmStartValidationImprovement": best_epoch == 0,
            "budgetScope": CONFIG["budgetScope"], "earlyStoppingImprovement": "current_loss < best_loss - min_delta"}


def train_head(initial_head, features, samples, val_features, validation, config, history_path):
    if any(row["split"] != "train" for row in samples) or any(row["split"] != "validation" for row in validation):
        raise ValueError("Head fitting requires train and new validation only")
    targets, mask = core.labels_tensor(samples)
    vt, vm = core.labels_tensor(validation)
    fixed, vf = coefficients(targets, mask), coefficients(vt, vm)
    core.set_seed(config["seed"])
    head = copy.deepcopy(initial_head).requires_grad_(True).eval()
    optimizer = torch.optim.AdamW(head.parameters(), lr=config["learningRate"], weight_decay=CONFIG["head"]["weightDecay"])

    def step(epoch, deadline, partial):
        deadline.guard()
        head.train()
        optimizer.zero_grad(set_to_none=True)
        value = loss(head(features), targets, mask, "balanced", fixed)
        if not torch.isfinite(value):
            raise ValueError("Nonfinite head loss")
        value.backward()
        norm = nn.utils.clip_grad_norm_(head.parameters(), CONFIG["head"]["gradientClip"], error_if_nonfinite=True)
        optimizer.step()
        partial["completedBatches"] = 1
        deadline.guard()
        return {"trainingLoss": float(value.detach()), "maxPreClipGradientNorm": float(norm)}

    def validate():
        head.eval()
        with torch.no_grad():
            return validation_losses(head(val_features), vt, vm, vf)

    options = {**CONFIG["head"], **config, "printEvery": 50}
    result = run_loop(head, step, validate, lambda: None, options, history_path)
    return head.eval(), {**options, **result, "optimizer": "AdamW", "optimizerStateReset": True,
                         "warmStartSource": "sealed v5 H2 head", "batchSize": len(samples),
                         "trainOnlyLossCoefficients": coefficient_record(fixed),
                         "validationLossDefinition": CONFIG["validationLoss"], "environmentAfter": core.environment()}


def tail_optimizer(model, config):
    groups = [{"params": [value for name, value in model.named_parameters() if value.requires_grad and name.startswith(prefix)], "lr": rate}
              for prefix, rate in [("encoder.", config["tailLearningRate"]), ("head.", config["headLearningRate"])]]
    return torch.optim.AdamW(groups, weight_decay=CONFIG["tail"]["weightDecay"])


def gradient_smoke(model, prefix, samples, fixed, config):
    smoke = copy.deepcopy(model)
    names = configure_tail(smoke)
    immutable = immutable_snapshot(smoke)
    before = {name: value.detach().clone() for name, value in smoke.named_parameters() if value.requires_grad}
    targets, mask = core.labels_tensor(samples)
    optimizer = tail_optimizer(smoke, config)
    optimizer.zero_grad(set_to_none=True)
    value = loss(from_prefix(smoke, prefix), targets, mask, "balanced", fixed)
    value.backward()
    gradients = {name: {"present": parameter.grad is not None,
                        "finite": bool(torch.isfinite(parameter.grad).all()) if parameter.grad is not None else False}
                 for name, parameter in smoke.named_parameters() if parameter.requires_grad}
    if not torch.isfinite(value) or not all(row["present"] and row["finite"] for row in gradients.values()):
        raise ValueError("Missing or nonfinite gradient")
    if any(value.grad is not None for value in smoke.parameters() if not value.requires_grad):
        raise ValueError("Gradient reached frozen parameter")
    nn.utils.clip_grad_norm_([value for value in smoke.parameters() if value.requires_grad], 1, error_if_nonfinite=True)
    optimizer.step()
    assert_immutable(smoke, immutable)
    changed = [name for name, value in smoke.named_parameters() if name in before and not torch.equal(value, before[name])]
    if not any(name.startswith("encoder.") for name in changed) or not any(name.startswith("head.") for name in changed):
        raise ValueError("Both trainable groups must update")
    return {"status": "PASS_THROWAWAY_TRAIN_ONLY_SMOKE", "sampleIds": [row["sampleId"] for row in samples],
            "trainableNames": names, "gradients": gradients, "changedNames": changed, "candidateMutated": False,
            "frozenParametersAndBuffersUnchanged": True}


def train_tail(initial, prefix, samples, val_prefix, validation, config, head_config, epoch_zero_logits, history_path):
    if any(row["split"] != "train" for row in samples) or any(row["split"] != "validation" for row in validation):
        raise ValueError("Tail fitting requires train and new validation only")
    model = copy.deepcopy(initial)
    names = configure_tail(model)
    immutable = immutable_snapshot(model)
    targets, mask = core.labels_tensor(samples)
    vt, vm = core.labels_tensor(validation)
    fixed, vf = coefficients(targets, mask), coefficients(vt, vm)
    optimizer = tail_optimizer(model, config)
    with torch.no_grad():
        parity = compare(from_prefix(model, val_prefix), epoch_zero_logits, "head to tail epoch0 all new validation")
    rng = torch.Generator().manual_seed(head_config["seed"])
    skipped = [0]

    def step(epoch, deadline, partial):
        total, maximum = 0., 0.
        order = torch.randperm(len(samples), generator=rng)
        for offset in range(0, len(samples), CONFIG["tail"]["batchSize"]):
            deadline.guard()
            indices = order[offset:offset + CONFIG["tail"]["batchSize"]]
            if not float(mask[indices].sum()):
                skipped[0] += 1
                continue
            optimizer.zero_grad(set_to_none=True)
            value = loss(from_prefix(model, prefix[indices]), targets[indices], mask[indices], "balanced", fixed)
            if not torch.isfinite(value):
                raise ValueError("Nonfinite tail loss")
            value.backward()
            norm = nn.utils.clip_grad_norm_([value for value in model.parameters() if value.requires_grad], 1, error_if_nonfinite=True)
            optimizer.step()
            if any(not torch.isfinite(value).all() for value in model.parameters() if value.requires_grad):
                raise ValueError("Nonfinite tail parameter")
            total += float(value.detach()) * len(indices)
            maximum = max(maximum, float(norm))
            partial["completedBatches"] += 1
            deadline.guard()
        return {"trainingLoss": total / len(samples), "maxPreClipGradientNorm": maximum}

    def validate():
        with torch.no_grad():
            return validation_losses(from_prefix(model, val_prefix), vt, vm, vf)

    result = run_loop(model, step, validate, lambda: assert_immutable(model, immutable),
                      {**CONFIG["tail"], **config}, history_path)
    return model.eval(), {**CONFIG["tail"], **config, **result, "seed": head_config["seed"], "loss": "balanced",
                         "augmentations": [0, 1, 2, 3], "optimizer": "AdamW", "optimizerStateReset": True,
                         "warmStartStateFingerprint": state_fingerprint(initial), "epochZeroParity": parity,
                         "trainableNames": names, "skippedAllUnknownBatches": skipped[0],
                         "trainOnlyLossCoefficients": coefficient_record(fixed), "frozenParametersAndBuffersUnchanged": True,
                         "immutableTensorRecords": tensor_records(immutable), "environmentAfter": core.environment()}
