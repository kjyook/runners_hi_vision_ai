"""Single predeclared B run, with an epoch-zero checkpoint and frozen-state audit."""

import copy
import signal
import time

import torch
from torch import nn

from contract import CONFIG, SEED
from model import assert_immutable, compare, configure_tail, from_prefix, immutable_snapshot, tensor_records
from shared import core, training


def optimizer_for(model):
    groups = [{"params": [value for name, value in model.named_parameters() if value.requires_grad and name.startswith(prefix)], "lr": rate}
              for prefix, rate in [("encoder.", CONFIG["tail"]["tailLearningRate"]), ("head.", CONFIG["tail"]["headLearningRate"])]]
    return torch.optim.AdamW(groups, weight_decay=CONFIG["tail"]["weightDecay"])


def gradient_smoke(model, prefix, samples, positive_weights):
    """A single throw-away training step never affects either candidate."""
    smoke = copy.deepcopy(model)
    names = configure_tail(smoke)
    immutable = immutable_snapshot(smoke)
    before = {name: value.detach().clone() for name, value in smoke.named_parameters() if value.requires_grad}
    targets, mask = core.labels_tensor(samples)
    optimizer = optimizer_for(smoke)
    optimizer.zero_grad(set_to_none=True)
    loss = training.masked_loss(from_prefix(smoke, prefix), targets, mask, positive_weights)
    loss.backward()
    gradients = {name: {"present": value.grad is not None,
                        "finite": bool(torch.isfinite(value.grad).all()) if value.grad is not None else False,
                        "nonzero": bool(value.grad.abs().max() > 0) if value.grad is not None else False}
                 for name, value in smoke.named_parameters() if value.requires_grad}
    if not bool(torch.isfinite(loss)) or not all(row["present"] and row["finite"] for row in gradients.values()):
        raise ValueError("Missing or nonfinite smoke gradient")
    if any(value.grad is not None for value in smoke.parameters() if not value.requires_grad):
        raise ValueError("Gradient reached a frozen parameter")
    nn.utils.clip_grad_norm_([value for value in smoke.parameters() if value.requires_grad], CONFIG["tail"]["gradientClip"], error_if_nonfinite=True)
    optimizer.step()
    assert_immutable(smoke, immutable)
    changed = [name for name, value in smoke.named_parameters() if name in before and not torch.equal(value, before[name])]
    if not any(name.startswith("encoder.") for name in changed) or not any(name.startswith("head.") for name in changed):
        raise ValueError("Smoke step did not update both trainable groups")
    return {"status": "PASS_THROWAWAY_TRAIN_ONLY_GRADIENT_SMOKE", "sampleIds": [sample["sampleId"] for sample in samples],
            "loss": float(loss.detach()), "trainableNames": names, "gradients": gradients,
            "changedNames": changed, "frozenParametersAndBuffersUnchanged": True,
            "candidateModelMutated": False, "trainingSteps": 1}


class BudgetExpired(Exception):
    pass


def train_tail(model, train_prefix, train_samples, validation_prefix, validation_samples, positive_weights, epoch_zero_logits):
    config = CONFIG["tail"]
    model = copy.deepcopy(model)
    names = configure_tail(model)
    immutable = immutable_snapshot(model)
    targets, mask = core.labels_tensor(train_samples)
    validation_targets, validation_mask = core.labels_tensor(validation_samples)
    optimizer = optimizer_for(model)
    with torch.no_grad():
        initial_logits = from_prefix(model, validation_prefix)
        epoch_zero_parity = compare(initial_logits, epoch_zero_logits, 1e-4, 1e-4, "A-to-B epoch0 all validation24")
        best_loss = float(training.masked_loss(initial_logits, validation_targets, validation_mask))
    if not torch.isfinite(initial_logits).all() or not torch.isfinite(torch.tensor(best_loss)):
        raise ValueError("Invalid epoch-zero checkpoint")
    best_state, best_epoch, stale = copy.deepcopy(model.state_dict()), 0, 0
    history = [{"epoch": 0, "validationLoss": best_loss, "trainingLoss": None, "checkpointSelected": True}]
    rng = torch.Generator().manual_seed(SEED)
    stop_reason, partial_epoch, completed_epochs = "max_epochs", None, 0
    skipped_unknown_batches = 0
    started = time.perf_counter()

    def expired(signum, frame):
        raise BudgetExpired("B fitting hard wall budget expired")

    previous_handler = signal.signal(signal.SIGALRM, expired)
    signal.setitimer(signal.ITIMER_REAL, config["hardWallBudgetSeconds"])
    try:
        for epoch in range(1, config["maxEpochs"] + 1):
            epoch_started = time.perf_counter()
            partial_epoch = {"epoch": epoch, "completedBatches": 0, "selectedForCheckpoint": False}
            total_loss, known_count, max_gradient_norm = 0.0, 0.0, 0.0
            order = torch.randperm(len(train_samples), generator=rng)
            for index in range(0, len(order), config["batchSize"]):
                selected = order[index:index + config["batchSize"]]
                known = float(mask[selected].sum())
                if not known:
                    skipped_unknown_batches += 1
                    continue
                optimizer.zero_grad(set_to_none=True)
                loss = training.masked_loss(from_prefix(model, train_prefix[selected]), targets[selected], mask[selected], positive_weights)
                if not torch.isfinite(loss):
                    raise ValueError("Nonfinite B training loss")
                loss.backward()
                norm = nn.utils.clip_grad_norm_([value for value in model.parameters() if value.requires_grad], config["gradientClip"], error_if_nonfinite=True)
                optimizer.step()
                if any(not torch.isfinite(value).all() for value in model.parameters() if value.requires_grad):
                    raise ValueError("Nonfinite B parameters")
                max_gradient_norm = max(max_gradient_norm, float(norm))
                total_loss += float(loss.detach()) * known
                known_count += known
                partial_epoch["completedBatches"] += 1
            assert_immutable(model, immutable)
            with torch.no_grad():
                validation_loss = float(training.masked_loss(from_prefix(model, validation_prefix), validation_targets, validation_mask))
            if not torch.isfinite(torch.tensor(validation_loss)):
                raise ValueError("Nonfinite B validation loss")
            selected = validation_loss < best_loss - CONFIG["checkpointMinimumDelta"]
            if selected:
                best_loss, best_epoch, best_state, stale = validation_loss, epoch, copy.deepcopy(model.state_dict()), 0
            else:
                stale += 1
            completed_epochs = epoch
            history.append({"epoch": epoch, "trainingLoss": total_loss / max(1, known_count), "validationLoss": validation_loss,
                            "checkpointSelected": selected, "elapsedSeconds": time.perf_counter() - epoch_started,
                            "maxPreClipGradientNorm": max_gradient_norm, "knownAxisValues": int(known_count)})
            partial_epoch = None
            print(f"TAIL epoch={epoch} validationBCE={validation_loss:.8f} bestEpoch={best_epoch} stale={stale}", flush=True)
            if stale >= config["patience"]:
                stop_reason = "early_stopping"
                break
    except BudgetExpired:
        stop_reason = "hard_wall_budget"
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        signal.signal(signal.SIGALRM, previous_handler)
    elapsed = time.perf_counter() - started
    model.load_state_dict(best_state, strict=True)
    assert_immutable(model, immutable)
    model.eval()
    details = {**config, "seed": SEED, "device": "cpu", "cpuThreads": torch.get_num_threads(),
               "optimizer": "AdamW", "trainableNames": names, "epochsRun": completed_epochs,
               "bestEpoch": best_epoch, "bestValidationLoss": best_loss, "epochZeroParity": epoch_zero_parity,
               "noFineTuningValidationImprovement": best_epoch == 0, "history": history,
               "stopReason": stop_reason, "partialEpoch": partial_epoch, "elapsedSeconds": elapsed,
               "positiveWeightsTrainOnly": positive_weights.tolist(), "unknownGroundTruthMasked": True,
               "skippedAllUnknownBatches": skipped_unknown_batches, "frozenParametersAndBuffersUnchanged": True,
               "immutableTensorRecordsBeforeAndAfter": tensor_records(immutable),
               "validationLossDefinition": CONFIG["validationLoss"], "checkpointMinimumDelta": CONFIG["checkpointMinimumDelta"]}
    return model, details
