"""Actual train/validation image contract and unknown-loss checks; no backbone."""

import argparse
import json
import sys
from pathlib import Path

sys.dont_write_bytecode = True
from contract import ARMS, now, record, save_json, source_records, validate_arm_image_evidence, validate_arm_manifests, verify_record


def preflight(args):
    from shared import core, training
    import hashlib
    import numpy as np
    import torch
    from PIL import Image, ImageOps

    protocol = record(args.protocol)
    if protocol["sha256"] != args.expected_protocol_sha:
        raise ValueError("Protocol SHA mismatch")
    parity = record(args.parity_criteria)
    criteria = json.loads(args.parity_criteria.read_text())
    if criteria.get("protocolSha256") != protocol["sha256"]:
        raise ValueError("Parity criteria point to another protocol")
    v2_selection = json.loads(args.v2_selection.read_text())
    verify_record(v2_selection["dataset"]["manifest"])
    v2_manifest = json.loads(Path(v2_selection["dataset"]["manifest"]["path"]).read_text())
    paths = {"control": args.control_manifest, "diverse": args.diverse_manifest}
    expected = {"control": args.expected_control_sha, "diverse": args.expected_diverse_sha}
    manifests = {arm: json.loads(path.read_text()) for arm, path in paths.items()}
    design = validate_arm_manifests(manifests, v2_manifest)
    samples, evidence = {}, {}
    for arm in ARMS:
        _, samples[arm], evidence[arm] = core.read_manifest(paths[arm], {"train", "validation"}, {"train", "validation"})
        if evidence[arm]["manifest"]["sha256"] != expected[arm]:
            raise ValueError(f"Unexpected {arm} manifest")
    design.update(validate_arm_image_evidence(evidence, v2_selection["dataset"]))
    unique = {sample["sampleId"]: sample for arm in ARMS for sample in samples[arm]}
    inputs, counts = [], {}
    for sample in unique.values():
        tensor = core.image_tensor(sample["path"], 1).numpy()
        if tensor.shape != (1, 3, 224, 224) or tensor.dtype != np.float32 or not np.isfinite(tensor).all():
            raise ValueError("Invalid full-view preprocessed tensor")
        with Image.open(sample["path"]) as original:
            width, height = ImageOps.exif_transpose(original).size
        inputs.append({"sampleId": sample["sampleId"], "split": sample["split"], "width": width, "height": height,
                       "inputShape": [1, 3, 224, 224], "inputSha256": hashlib.sha256(tensor.tobytes()).hexdigest()})
    for arm in ARMS:
        counts[arm] = {split: {axis: {label: sum(sample["labels"][axis] == label for sample in samples[arm] if sample["split"] == split)
                                             for label in ["yes", "no", "unknown"]} for axis in core.AXES}
                       for split in ["train", "validation"]}
    all_unknown = [sample for sample in unique.values() if all(sample["labels"][axis] == "unknown" for axis in core.AXES)]
    if len(all_unknown) != args.expected_all_unknown or any(sample["split"] != "train" for sample in all_unknown):
        raise ValueError("Unexpected all-unknown sample count/split")
    targets, mask = core.labels_tensor(all_unknown)
    logits = torch.full((len(all_unknown), 4), 10000.0, requires_grad=True)
    loss = training.masked_loss(logits, targets, mask)
    loss.backward()
    if float(loss) != 0 or not bool(torch.equal(logits.grad, torch.zeros_like(logits.grad))):
        raise ValueError("Unknown-only labels affected loss/gradient")
    unknown_metrics = core.metrics(logits.detach().numpy(), all_unknown, dict.fromkeys(core.AXES, 0.5))
    if any(value["known"] != 0 for value in unknown_metrics.values()):
        raise ValueError("Unknown-only labels affected metric denominators")
    known_logits = torch.tensor([[0.2, -0.5, 0.4, -0.2]], requires_grad=True)
    known_targets, known_mask = torch.tensor([[1.0, 0.0, 1.0, 0.0]]), torch.ones(1, 4)
    known_loss = training.masked_loss(known_logits, known_targets, known_mask)
    mixed_loss = training.masked_loss(torch.cat([known_logits, logits.detach()]), torch.cat([known_targets, targets]), torch.cat([known_mask, mask]))
    if not bool(torch.equal(known_loss, mixed_loss)):
        raise ValueError("Unknown rows changed known-row loss")
    sources = source_records()
    source_expected = {item["path"]: item for item in v2_selection["sourceRecords"]}
    if any(item != source_expected[item["path"]] for item in sources["readOnlyV2Dependencies"]):
        raise ValueError("v2 source lineage changed")
    save_json(args.output, {"status": "PASS_V3_ACTUAL_TRAINVAL_PREPROCESS_AND_UNKNOWN_MASK", "finishedAt": now(),
                            "protocol": protocol, "parityCriteria": parity, "sourceRecords": sources, "datasets": evidence,
                            "design": design, "uniqueFitImages": len(unique), "inputRows": inputs, "labelCounts": counts,
                            "unknownCheck": {"sampleIds": [sample["sampleId"] for sample in all_unknown], "count": len(all_unknown),
                                             "unknownOnlyLoss": float(loss.detach()), "unknownOnlyGradientAllZero": True,
                                             "metricKnownCountAllZero": True, "knownLossUnchangedByUnknownRows": True,
                                             "normalizationPolicy": "All train images remain in train-only feature normalization; unknown masks supervise no label"},
                            "heldoutManifestRead": False, "backboneExecuted": False, "actualTrainingPerformed": False}, exclusive=True)
    print("PASS_V3_ACTUAL_TRAINVAL_PREPROCESS_AND_UNKNOWN_MASK", "uniqueImages", len(unique), "allUnknownTrain", len(all_unknown), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--control-manifest", type=Path, required=True)
    parser.add_argument("--diverse-manifest", type=Path, required=True)
    parser.add_argument("--expected-control-sha", required=True)
    parser.add_argument("--expected-diverse-sha", required=True)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--expected-protocol-sha", required=True)
    parser.add_argument("--parity-criteria", type=Path, required=True)
    parser.add_argument("--v2-selection", type=Path, default=Path(".local/vision-classifiers-v2/training/run1/final-selection.json"))
    parser.add_argument("--expected-all-unknown", type=int, default=2)
    parser.add_argument("--output", type=Path, required=True)
    preflight(parser.parse_args())
