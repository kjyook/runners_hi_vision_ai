"""Durable completed-epoch recovery and cooperative SIGINT/SIGTERM stopping."""

from __future__ import annotations

import copy
import json
import math
import os
import random
import signal
import time
from pathlib import Path

import numpy as np
import torch
from torch import nn

from contract import CONFIG, now, record, save_json
from model import assert_immutable, configure_tail, from_prefix, immutable_snapshot, state_fingerprint
from objectives import coefficient_record, coefficients, loss, validation_losses
from trainers import BudgetExpired, Deadline, Journal, phase_time, tail_optimizer
from shared import core


class UserStop(Exception):
    pass


class StopSignals:
    """Handlers never raise inside an optimizer step or checkpoint write."""

    def __init__(self):
        self.events, self.previous = [], {}

    @property
    def requested(self):
        return bool(self.events)

    def request(self, signum, frame=None):
        self.events.append({"signal": signal.Signals(signum).name, "wallTime": now(),
                            "monotonicSeconds": time.perf_counter()})

    def guard(self):
        if self.requested:
            raise UserStop("User requested graceful stop")

    def __enter__(self):
        for signum in [signal.SIGINT, signal.SIGTERM]:
            self.previous[signum] = signal.signal(signum, self.request)
        return self

    def __exit__(self, *args):
        for signum, handler in self.previous.items():
            signal.signal(signum, handler)


def rng_snapshot(generator):
    numpy_state = np.random.get_state()
    return {"python": random.getstate(),
            "numpy": {"name": numpy_state[0], "keys": numpy_state[1].tolist(),
                      "position": numpy_state[2], "hasGaussian": numpy_state[3], "cachedGaussian": numpy_state[4]},
            "torchCpu": torch.get_rng_state().clone(), "orderGenerator": generator.get_state().clone()}


def restore_rng(state, generator):
    random.setstate(state["python"])
    item = state["numpy"]
    np.random.set_state((item["name"], np.asarray(item["keys"], dtype=np.uint32), item["position"],
                         item["hasGaussian"], item["cachedGaussian"]))
    torch.set_rng_state(state["torchCpu"])
    generator.set_state(state["orderGenerator"])


def training_snapshot(model, optimizer, generator, epoch, losses):
    return {"epoch": epoch, "losses": dict(losses), "model": copy.deepcopy(model.state_dict()),
            "optimizer": copy.deepcopy(optimizer.state_dict()), "rng": rng_snapshot(generator)}


def restore_training_snapshot(model, optimizer, generator, state):
    model.load_state_dict(state["model"], strict=True)
    optimizer.load_state_dict(state["optimizer"])
    restore_rng(state["rng"], generator)


def restore_recovery(model, optimizer, generator, checkpoint, expected_context, which="current"):
    """Restore a complete boundary, including moments/RNG; no partial state is accepted."""
    if (checkpoint.get("schemaVersion") != 1 or checkpoint.get("kind") != "COMPLETE_EPOCH_RECOVERY"
            or checkpoint.get("context") != expected_context or which not in {"current", "best"}):
        raise ValueError("Recovery checkpoint context/format differs")
    if checkpoint["current"]["epoch"] != checkpoint["completedEpoch"] or checkpoint["best"]["epoch"] != checkpoint["bestEpoch"]:
        raise ValueError("Recovery checkpoint epoch metadata differs")
    restore_training_snapshot(model, optimizer, generator, checkpoint[which])
    return checkpoint[which]["epoch"]


class RecoveryStore:
    """One immutable, fsynced model+optimizer+RNG checkpoint per complete epoch."""

    def __init__(self, directory, context):
        self.directory, self.context = Path(directory), context
        self.directory.mkdir(parents=True, exist_ok=True)
        self.records = []

    def write(self, current, best, metadata):
        epoch = current["epoch"]
        path = self.directory / f"epoch-{epoch:04d}.pt"
        temporary = path.with_suffix(".pt.tmp")
        if path.exists() or temporary.exists():
            raise FileExistsError("Never overwrite a completed recovery checkpoint")
        started = phase_time()
        payload = {"schemaVersion": 1, "kind": "COMPLETE_EPOCH_RECOVERY", "context": self.context,
                   "completedEpoch": epoch, "bestEpoch": best["epoch"], "current": current, "best": best,
                   "metadata": metadata, "snapshotStarted": started,
                   "partialEpochIncluded": False, "optimizerAndRngIncludedForCurrentAndBest": True}
        with temporary.open("xb") as stream:
            torch.save(payload, stream)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        descriptor = os.open(self.directory, os.O_RDONLY)
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)
        committed = phase_time()
        item = {"epoch": epoch, "bestEpoch": best["epoch"], "checkpoint": record(path),
                "snapshotStarted": started, "committed": committed,
                "diskWriteSeconds": committed["monotonicSeconds"] - started["monotonicSeconds"]}
        save_json(path.with_suffix(".json"), item)
        self.records.append(item)
        return item


def run_recoverable_loop(model, optimizer, generator, step_epoch, validate, check_invariants,
                         config, history_path, recovery_store, stop, clock=time.perf_counter):
    """Commit only a complete validation+checkpoint boundary; always restore its best."""
    started = clock()
    times = {"trainingStart": phase_time(clock)}
    deadline = Deadline(config["loopBudgetSeconds"], clock)
    initial_fingerprint = state_fingerprint(model)
    losses = validate()
    if not math.isfinite(losses["balancedBCE"]):
        raise ValueError("Nonfinite epoch0 loss")
    check_invariants()
    current = training_snapshot(model, optimizer, generator, 0, losses)
    best = copy.deepcopy(current)
    completed, stale, stop_reason, partial = 0, 0, "max_epochs", None
    journal = Journal(history_path)
    epoch0_checkpoint = recovery_store.write(current, best, {"patienceCounter": 0,
        "loopElapsedBeforeWriteSeconds": clock() - deadline.start, "loopBudgetSeconds": config["loopBudgetSeconds"],
        "maxAdditionalEpochs": config["maxEpochs"], "historyBeforeCurrentCommit": []})
    journal.append({"epoch": 0, "trainingLoss": None, **losses, "checkpointSelected": True,
                    "recoveryCheckpoint": epoch0_checkpoint, "completedAfterDeadline": deadline.expired()})
    epoch_zero_seconds = clock() - deadline.start
    try:
        for epoch in range(1, config["maxEpochs"] + 1):
            stop.guard()
            deadline.guard()
            begin = clock()
            partial = {"epoch": epoch, "completedBatches": 0, "selectedForCheckpoint": False}
            details = step_epoch(epoch, deadline, partial, stop)
            stop.guard()
            deadline.guard()
            losses = validate()
            if not math.isfinite(losses["balancedBCE"]):
                raise ValueError("Nonfinite validation loss")
            check_invariants()
            stop.guard()
            # A signal during the following atomic save does not tear this complete boundary.
            chosen = losses["balancedBCE"] < best["losses"]["balancedBCE"] - config["minDelta"]
            new_current = training_snapshot(model, optimizer, generator, epoch, losses)
            new_best = copy.deepcopy(new_current) if chosen else best
            new_stale = 0 if chosen else stale + 1
            checkpoint = recovery_store.write(new_current, new_best, {
                "patienceCounter": new_stale, "loopElapsedBeforeWriteSeconds": clock() - deadline.start,
                "loopBudgetSeconds": config["loopBudgetSeconds"], "maxAdditionalEpochs": config["maxEpochs"],
                "historyBeforeCurrentCommit": [{k: v for k, v in row.items() if k != "recoveryCheckpoint"} for row in journal.rows]})
            current, best, stale, completed = new_current, new_best, new_stale, epoch
            journal.append({"epoch": epoch, **details, **losses, "checkpointSelected": chosen,
                "elapsedSeconds": clock() - begin, "completedBatches": partial["completedBatches"],
                "recoveryCheckpoint": checkpoint, "completedAfterDeadline": deadline.expired()})
            partial = None
            print(f"RESUME T0 epoch={epoch} balancedBCE={losses['balancedBCE']:.9f} best={best['epoch']} durable=1", flush=True)
            stop.guard()
            if deadline.expired():
                stop_reason = "time_budget"
                break
            if stale >= config["patience"]:
                stop_reason = "early_stop"
                break
    except (UserStop, BudgetExpired) as error:
        stop_reason = "user_requested_stop" if isinstance(error, UserStop) else "time_budget"
        if partial:
            journal.append({"event": "partial_epoch_discarded", **partial, "checkpointSelected": False,
                            "reason": stop_reason})
    finally:
        times["loopEnd"] = phase_time(clock)
        journal.close()
    # Roll back optimizer and every RNG as well as model; partial epoch work cannot leak.
    restore_training_snapshot(model, optimizer, generator, best)
    times["bestCheckpointRestored"] = phase_time(clock)
    check_invariants()
    times["invariantsChecked"] = phase_time(clock)
    loop_elapsed = times["loopEnd"]["monotonicSeconds"] - deadline.start
    return {"initialStateFingerprint": initial_fingerprint, "bestStateFingerprint": state_fingerprint(model),
            "bestEpoch": best["epoch"], "sourceBestEpoch": 35, "epochInterpretation": "additional epochs after run1 best35; fresh optimizer/RNG trajectory",
            "bestValidationLoss": best["losses"]["balancedBCE"], "epochsRun": completed,
            "history": [row for row in journal.rows if "event" not in row], "rawHistoryEvents": journal.rows,
            "historyArtifact": record(history_path), "stopReason": stop_reason, "partialEpoch": partial,
            "patienceCounter": stale, "phaseTimes": times, "loopElapsedSeconds": loop_elapsed,
            "elapsedSeconds": clock() - started, "loopBudgetSeconds": config["loopBudgetSeconds"],
            "deadlineOvershootSeconds": max(0, loop_elapsed - config["loopBudgetSeconds"]),
            "epochZeroSecondsIncludedInLoopBudget": epoch_zero_seconds,
            "restoreAndInvariantSeconds": times["invariantsChecked"]["monotonicSeconds"] - times["loopEnd"]["monotonicSeconds"],
            "epochZeroEligible": True, "noWarmStartValidationImprovement": best["epoch"] == 0,
            "checkpointMinimumDelta": config["minDelta"], "recoveryCheckpoints": recovery_store.records,
            "latestCompleteRecoveryCheckpoint": recovery_store.records[-1],
            "restoredBestModelOptimizerAndRng": True, "stopSignals": list(stop.events),
            "partialUpdatesPersisted": False, "strictWholeProcessDeadlinePromised": False,
            "budgetScope": "epoch0, updates, validation, best decisions and disk checkpoints; restoration/export separate"}


def train_resume_tail(initial, prefixes, samples, val_prefixes, validation, config, output, context, stop):
    if any(row["split"] != "train" for row in samples) or any(row["split"] != "validation" for row in validation):
        raise ValueError("Only authenticated train/new validation may fit")
    core.set_seed(config["seed"])
    model = copy.deepcopy(initial)
    names = configure_tail(model)
    immutable = immutable_snapshot(model)
    targets, mask = core.labels_tensor(samples)
    vt, vm = core.labels_tensor(validation)
    fixed, vf = coefficients(targets, mask), coefficients(vt, vm)
    optimizer = tail_optimizer(model, config)
    generator = torch.Generator().manual_seed(config["seed"])
    skipped = [0]

    def step(epoch, deadline, partial, stop):
        total, maximum = 0., 0.
        order = torch.randperm(len(samples), generator=generator)
        for offset in range(0, len(samples), config["batchSize"]):
            stop.guard()
            deadline.guard()
            indices = order[offset:offset + config["batchSize"]]
            if not float(mask[indices].sum()):
                skipped[0] += 1
                continue
            optimizer.zero_grad(set_to_none=True)
            value = loss(from_prefix(model, prefixes[indices]), targets[indices], mask[indices], "balanced", fixed)
            if not torch.isfinite(value):
                raise ValueError("Nonfinite resumed loss")
            value.backward()
            norm = nn.utils.clip_grad_norm_([value for value in model.parameters() if value.requires_grad],
                                           config["gradientClip"], error_if_nonfinite=True)
            optimizer.step()
            if any(not torch.isfinite(value).all() for value in model.parameters() if value.requires_grad):
                raise ValueError("Nonfinite resumed parameter")
            partial["completedBatches"] += 1
            total += float(value.detach()) * len(indices)
            maximum = max(maximum, float(norm))
            stop.guard()
            deadline.guard()
        return {"trainingLoss": total / len(samples), "maxPreClipGradientNorm": maximum}

    def validate():
        with torch.no_grad():
            return validation_losses(from_prefix(model, val_prefixes), vt, vm, vf)

    store = RecoveryStore(output / "recovery", context)
    result = run_recoverable_loop(model, optimizer, generator, step, validate,
                                  lambda: assert_immutable(model, immutable), config,
                                  output / "history/T0.jsonl", store, stop)
    return model.eval(), {**config, **result, "optimizer": "AdamW", "optimizerStateReset": True,
        "rngResetAtWarmstart": True, "warmStartStateFingerprint": state_fingerprint(initial),
        "trainOnlyLossCoefficients": coefficient_record(fixed), "trainableNames": names,
        "frozenParametersAndBuffersUnchanged": True, "skippedAllUnknownBatches": skipped[0],
        "environmentAfter": core.environment()}
