"""Synthetic recovery/stop regressions; no training or heldout images are opened."""

import copy
import json
import os
import random
import signal
import tempfile
import unittest
from pathlib import Path

import numpy as np
import torch
from torch import nn

from contract import record
from resume_cache import verify_prefix_arrays
from resume_contract import PROTOCOL, PROTOCOL_SHA, validate_go, validate_numbers
from resume_fit import copy_preserved
from resume_trainers import (RecoveryStore, StopSignals, restore_recovery, rng_snapshot,
                             run_recoverable_loop, training_snapshot)


def setup_toy(seed=17):
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    model = nn.Linear(2, 1)
    return model, torch.optim.AdamW(model.parameters(), lr=.02), torch.Generator().manual_seed(seed)


def update(model, optimizer, generator):
    order = torch.randperm(4, generator=generator)
    noise = random.random() + float(np.random.random()) + float(torch.rand(()))
    features = torch.tensor([[.1, .2], [.3, -.2], [.7, .6], [-.1, .4]])[order]
    target = torch.tensor([[.1], [.2], [-.2], [.4]])[order] + noise * .01
    optimizer.zero_grad(set_to_none=True)
    value = ((model(features) - target) ** 2).mean()
    value.backward()
    optimizer.step()
    return float(value.detach())


def load(path):
    return torch.load(path, weights_only=True, map_location="cpu")


class ResumeTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.directory = Path(self.temp.name)

    def tearDown(self):
        self.temp.cleanup()

    def equal(self, left, right):
        if isinstance(left, torch.Tensor):
            self.assertTrue(torch.equal(left, right))
        elif isinstance(left, dict):
            self.assertEqual(left.keys(), right.keys())
            for key in left:
                self.equal(left[key], right[key])
        elif isinstance(left, (list, tuple)):
            self.assertEqual(len(left), len(right))
            for a, b in zip(left, right):
                self.equal(a, b)
        else:
            self.assertEqual(left, right)

    def loop(self, model, optimizer, generator, stop, losses, step=None, **options):
        config = {"maxEpochs": len(losses) - 1, "patience": 8, "minDelta": 1e-5, "loopBudgetSeconds": 100}
        config.update(options.pop("config", {}))
        store = options.pop("store", RecoveryStore(self.directory / "recovery", {"fixture": 1}))
        counter = iter(losses)

        def validate():
            value = next(counter)
            return {"balancedBCE": value, "unweightedMaskedBCE": value}

        def normal(epoch, deadline, partial, stop):
            value = update(model, optimizer, generator)
            partial["completedBatches"] += 1
            return {"trainingLoss": value}

        return run_recoverable_loop(model, optimizer, generator, step or normal, validate, lambda: None,
                                    config, self.directory / "history.jsonl", store, stop, **options)

    def test_real_sigint_discards_partial_epoch_restores_complete_optimizer_rng(self):
        self.check_signal(signal.SIGINT)

    def test_real_sigterm_discards_partial_epoch_restores_complete_optimizer_rng(self):
        self.check_signal(signal.SIGTERM)

    def check_signal(self, signum):
        model, optimizer, generator = setup_toy()
        before_handler = signal.getsignal(signum)

        def step(epoch, deadline, partial, stop):
            value = update(model, optimizer, generator)
            partial["completedBatches"] = 1
            if epoch == 2:
                os.kill(os.getpid(), signum)
                stop.guard()
            return {"trainingLoss": value}

        with StopSignals() as stop:
            result = self.loop(model, optimizer, generator, stop, [1., .5, .3], step)
        self.assertEqual(signal.getsignal(signum), before_handler)
        self.assertEqual((result["epochsRun"], result["bestEpoch"], result["stopReason"]), (1, 1, "user_requested_stop"))
        self.assertEqual(result["partialEpoch"]["epoch"], 2)
        self.assertEqual(len(result["recoveryCheckpoints"]), 2)
        self.assertFalse((self.directory / "recovery/epoch-0002.pt").exists())
        recovered = load(self.directory / "recovery/epoch-0001.pt")
        self.equal(model.state_dict(), recovered["best"]["model"])
        self.equal(optimizer.state_dict(), recovered["best"]["optimizer"])
        self.equal(rng_snapshot(generator), recovered["best"]["rng"])

    def test_disk_recovery_continuation_matches_uninterrupted_optimizer_and_all_rng(self):
        model, optimizer, generator = setup_toy()
        update(model, optimizer, generator)
        state = training_snapshot(model, optimizer, generator, 1, {"balancedBCE": .5})
        store = RecoveryStore(self.directory / "recovery", {"source": "fixture"})
        saved = store.write(state, copy.deepcopy(state), {"patienceCounter": 0})
        update(model, optimizer, generator)
        update(model, optimizer, generator)
        expected = training_snapshot(model, optimizer, generator, 3, {"balancedBCE": .1})
        new_model, new_optimizer, new_generator = setup_toy(991)
        restored_epoch = restore_recovery(new_model, new_optimizer, new_generator, load(saved["checkpoint"]["path"]), {"source": "fixture"})
        self.assertEqual(restored_epoch, 1)
        update(new_model, new_optimizer, new_generator)
        update(new_model, new_optimizer, new_generator)
        actual = training_snapshot(new_model, new_optimizer, new_generator, 3, {"balancedBCE": .1})
        self.equal(actual, expected)

    def test_best_and_latest_each_keep_corresponding_optimizer_rng(self):
        model, optimizer, generator = setup_toy()
        result = self.loop(model, optimizer, generator, StopSignals(), [1., .3, .5])
        payload = load(self.directory / "recovery/epoch-0002.pt")
        self.assertEqual((payload["current"]["epoch"], payload["best"]["epoch"]), (2, 1))
        self.equal(optimizer.state_dict(), payload["best"]["optimizer"])
        restore_recovery(model, optimizer, generator, payload, {"fixture": 1}, "current")
        self.equal(optimizer.state_dict(), payload["current"]["optimizer"])
        self.assertEqual(result["bestEpoch"], 1)

    def test_min_delta_and_earlier_tie_are_preserved(self):
        model, optimizer, generator = setup_toy()
        result = self.loop(model, optimizer, generator, StopSignals(), [.5, .5 - .5e-5, .5 - 1e-5, .5 - 3e-5])
        self.assertEqual([row["checkpointSelected"] for row in result["history"]], [True, False, False, True])
        self.assertEqual(result["bestEpoch"], 3)

    def test_patience_retains_durable_epoch0_fallback(self):
        model, optimizer, generator = setup_toy()
        original = copy.deepcopy(model.state_dict())
        result = self.loop(model, optimizer, generator, StopSignals(), [.2, .3, .4], config={"patience": 1})
        self.assertEqual((result["stopReason"], result["bestEpoch"], result["epochsRun"]), ("early_stop", 0, 1))
        self.equal(original, model.state_dict())
        self.assertTrue((self.directory / "recovery/epoch-0000.pt").exists())

    def test_budget_mid_epoch_discards_updates_and_rng(self):
        model, optimizer, generator = setup_toy()
        clock_value = [0.]

        def step(epoch, deadline, partial, stop):
            update(model, optimizer, generator)
            partial["completedBatches"] = 1
            clock_value[0] = 2.
            deadline.guard()

        result = self.loop(model, optimizer, generator, StopSignals(), [1., .5], step,
                           config={"loopBudgetSeconds": 1}, clock=lambda: clock_value[0])
        self.assertEqual((result["stopReason"], result["epochsRun"], result["bestEpoch"]), ("time_budget", 0, 0))
        self.assertEqual(result["partialEpoch"]["completedBatches"], 1)
        self.equal(rng_snapshot(generator), load(self.directory / "recovery/epoch-0000.pt")["best"]["rng"])

    def test_signal_during_atomic_checkpoint_finishes_only_current_complete_epoch(self):
        model, optimizer, generator = setup_toy()
        stop = StopSignals()

        class StopAfterCommit(RecoveryStore):
            def write(self, current, best, metadata):
                item = super().write(current, best, metadata)
                if current["epoch"] == 1:
                    stop.request(signal.SIGTERM)
                return item

        result = self.loop(model, optimizer, generator, stop, [1., .5, .3],
                           store=StopAfterCommit(self.directory / "recovery", {"fixture": 1}))
        self.assertEqual((result["stopReason"], result["epochsRun"], result["bestEpoch"]), ("user_requested_stop", 1, 1))
        self.assertIsNone(result["partialEpoch"])

    def test_checkpoint_write_is_in_loop_budget(self):
        model, optimizer, generator = setup_toy()
        tick = [0.]

        class SlowCommit(RecoveryStore):
            def write(self, current, best, metadata):
                item = super().write(current, best, metadata)
                if current["epoch"] == 1:
                    tick[0] = 2.
                return item

        result = self.loop(model, optimizer, generator, StopSignals(), [1., .5, .3],
                           store=SlowCommit(self.directory / "recovery", {"fixture": 1}),
                           config={"loopBudgetSeconds": 1}, clock=lambda: tick[0])
        self.assertEqual((result["stopReason"], result["epochsRun"]), ("time_budget", 1))
        self.assertTrue(result["history"][-1]["completedAfterDeadline"])

    def test_checkpoint_collision_never_overwrites_previous_bytes(self):
        model, optimizer, generator = setup_toy()
        state = training_snapshot(model, optimizer, generator, 0, {"balancedBCE": .5})
        store = RecoveryStore(self.directory, {})
        first = store.write(state, state, {})
        with self.assertRaises(FileExistsError):
            store.write(state, state, {})
        self.assertEqual(record(first["checkpoint"]["path"]), first["checkpoint"])

    def test_partial_or_wrong_source_recovery_is_rejected(self):
        model, optimizer, generator = setup_toy()
        state = training_snapshot(model, optimizer, generator, 0, {"balancedBCE": .5})
        saved = RecoveryStore(self.directory, {"pin": 1}).write(state, state, {})
        payload = load(saved["checkpoint"]["path"])
        with self.assertRaises(ValueError):
            restore_recovery(model, optimizer, generator, payload, {"pin": 2})
        payload["kind"] = "PARTIAL_EPOCH"
        with self.assertRaises(ValueError):
            restore_recovery(model, optimizer, generator, payload, {"pin": 1})

    def test_cache_order_split_dtype_and_augmentation_are_bound(self):
        samples = [{"sampleId": str(i), "split": "train", "sha256": str(i) * 64} for i in range(2)] * 4
        rows = [{"sampleId": row["sampleId"], "split": "train", "augmentation": i // 2,
                 "imageSha256": row["sha256"]} for i, row in enumerate(samples)]
        arrays = np.zeros((8, 192, 7, 7), dtype=np.float32)
        ids = np.array([row["sampleId"] for row in samples])
        verify_prefix_arrays(arrays, ids, samples, rows)
        for mutate in [lambda a, i, r: (a.astype(np.float64), i, r),
                       lambda a, i, r: (a, i[::-1], r),
                       lambda a, i, r: (a, i, [{**r[0], "split": "test"}, *r[1:]]),
                       lambda a, i, r: (a, i, [{**r[0], "augmentation": 3}, *r[1:]])]:
            with self.assertRaises(ValueError):
                a, i, r = mutate(arrays, ids, rows)
                verify_prefix_arrays(a, i, samples, r)

    def test_go_binds_exact_source_and_prohibits_heldout(self):
        go = {"trainingAuthorized": True, "heldoutInferenceAuthorized": False,
              "resumeProtocolSha256": PROTOCOL_SHA, "sourceFreezeSha256": "abc"}
        validate_go(go, "abc")
        for change in [{"trainingAuthorized": False}, {"heldoutInferenceAuthorized": True}, {"sourceFreezeSha256": "other"}]:
            with self.assertRaises(ValueError):
                validate_go({**go, **change}, "abc")

    def test_protocol_rejects_changed_budget_epoch_or_optimizer(self):
        original = json.loads(PROTOCOL.read_text())
        self.assertEqual(validate_numbers(original)["maxEpochs"], 60)
        for key, value in [("maxAdditionalEpochs", 61), ("trainingLoopBudgetSeconds", 1801), ("optimizer", "SGD")]:
            modified = copy.deepcopy(original)
            modified["training"][key] = value
            with self.assertRaises(ValueError):
                validate_numbers(modified)

    def test_preserved_artifact_copy_is_exact_and_exclusive(self):
        source = self.directory / "source.bin"
        source.write_bytes(b"immutable-model-fixture")
        item = record(source)
        destination = self.directory / "copy.bin"
        self.assertEqual(copy_preserved(item, destination)["sha256"], item["sha256"])
        with self.assertRaises(FileExistsError):
            copy_preserved(item, destination)
        self.assertEqual(record(source), item)


if __name__ == "__main__":
    unittest.main()
