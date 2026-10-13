# v6 run2: best35 warmstart with durable stopping

The 2026-10-13 explicit user resumption authorizes a new bounded research round. The immutable run1 stopped at best35 without optimizer/RNG state. `resume_fit.py` therefore loads that exact model state and initializes AdamW plus Python/NumPy/Torch/order-generator RNG afresh. Additional epoch0 denotes run1 best35; additional epochs are not presented as continuation of the old optimizer trajectory.

The additive protocol at `.local/vision-classifiers-v6/resume-2026-10-13/protocol.json` fixes tail/head learning rates3e-6/3e-5, seed20261014, batch16, max60 additional epochs, patience8, minDelta1e-5, clip1, weight decay0.01 and a1800-second loop budget. Epoch0, updates, validation, best decisions and durable checkpoint writes are inside the budget; preprocessing, restoration and export are timed separately. A cap is not convergence.

Original source files, run1 outputs, canonical scientific protocol, thresholds/ranking implementation and dataset files remain unchanged. Only train352 and the same validation48 are read. Every reused prefix row is checked against its image/input SHA, role, augmentation and order; train1408 and the same validation48 prefix rows are used with the actual warmstarted T0 tail. The pretrained full-feature cache is never used for T0. BN, prefix and the original feature mean/scale stay fixed. Epoch0 logits/BCE must match run1 best35. Whole-image/cache, batch/single and throwaway train-only gradient checks precede updates.

The seven logical IDs remain R0/R1/R2/R3/H0/H1/T0. Six fixed candidates have hash-authenticated checkpoints/ONNX bytes copied to the new output, with their original validation evidence explicitly reused and zero new inference attributed to them. Only T0 is newly fitted; its epoch0 is the original best35 fallback. New metadata includes the resume protocol, authorization and run directory while preserving canonical protocol fields. Export manifest exactly mirrors final selection, allowing the existing evaluation/browser contract to consume run2 after a separate GO.

Each completed boundary including epoch0 creates an immutable `recovery/epoch-NNNN.pt`: current and best model states, their corresponding AdamW states, Python/NumPy/Torch/order-generator RNG, complete epoch, best epoch, patience, source/data context and timing. A temporary file is fsynced, atomically renamed, and the directory fsynced; a hashed commit sidecar and journal preserve timing. With60 epochs the full snapshots may consume several GiB. No earlier checkpoint is overwritten. SIGKILL/power loss may leave an uncommitted `.tmp`; only complete `.pt` records are recoverable.

SIGINT/SIGTERM handlers set a flag without raising during a native operation or disk write. Batch and validation boundaries honor it. A partial epoch is never checkpointed or selected; its model, optimizer and RNG changes are rolled back to the best complete state. If a signal arrives during an atomic save of an already validated epoch, that complete boundary is committed before stopping. A stop before the update loop records the preserved source checkpoint and performs zero update epochs. Export may finish as stop cleanup. Repeated signals do not silently kill RAM state.

`restore_recovery` validates the checkpoint context and restores either the latest complete boundary or its best boundary, including matching optimizer/RNG. Synthetic tests demonstrate bit-identical subsequent toy optimizer steps after disk recovery. This run's CLI intentionally starts from run1 best35 only; a future recovery invocation still needs explicit authorization and a declared remaining-epoch/time policy. It must not silently reset the budget.

Run only the new synthetic regressions (no image data opened):

```sh
.local/vision-classifiers-v1/env/bin/python -B -m unittest discover -s experiments/web-vision-classifiers-v6/training -p 'test_resume_contract.py' -v
```

Actual fitting requires the reviewed source-freeze and an exact parent GO JSON containing `trainingAuthorized:true`, `heldoutInferenceAuthorized:false`, `resumeProtocolSha256` and `sourceFreezeSha256`:

```sh
.local/vision-classifiers-v1/env/bin/python -B -u experiments/web-vision-classifiers-v6/training/resume_fit.py \
  --fit-go <parent-fit-go.json> --expected-fit-go-sha <sha256> \
  --source-freeze <resume-source-freeze.json> --expected-source-freeze-sha <sha256> \
  --output .local/vision-classifiers-v6/resume-2026-10-13/training/run2
```

Preserve the venv executable path without symlink resolution. Source/test readiness is not training execution. Heldout/diagnostic labels or images, test inference, browser execution and product/Git changes are outside this entrypoint. Freeze selection before any separately authorized evaluation.
