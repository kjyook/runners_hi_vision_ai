"""Evaluate both sealed v3 arms on new48 and diagnostic108, without retuning."""

import argparse
import json
import sys
from pathlib import Path

sys.dont_write_bytecode = True
from contract import EVALUATION_SPLITS, assert_eval_disjoint, now, record, save_json, validate_evaluation_roles, verify_record
from runtime import evaluate_entries, verify_selection


def evaluate(args):
    selection, seal_record = verify_selection(args.training_output)
    if args.output.exists():
        raise ValueError("Use a new evaluation directory")
    from shared import core
    core.set_seed(20261012)
    _, samples, dataset = core.read_manifest(args.manifest, EVALUATION_SPLITS)
    if dataset["manifest"]["sha256"] != args.expected_manifest_sha:
        raise ValueError("Heldout manifest SHA differs")
    role_counts = validate_evaluation_roles(samples)
    assert_eval_disjoint(samples, dataset["imageRecords"], selection)
    args.output.mkdir(parents=True)
    started_at = now()
    save_json(args.output / "evaluation-start.json", {"startedAt": started_at, "selectionSeal": seal_record,
                                                    "dataset": dataset, "roleCounts": role_counts, "selectedModelId": selection["selectedModelId"],
                                                    "retuningAllowed": False}, exclusive=True)
    results = evaluate_entries(selection["allModels"], selection["allCheckpoints"], samples, args.output,
                               selection["parityPolicy"], {"kind": "sealed-v3-arm", "selectionSeal": seal_record})
    verify_selection(args.training_output)
    verify_record(seal_record)
    _, _, final_dataset = core.read_manifest(args.manifest, EVALUATION_SPLITS)
    if final_dataset != dataset:
        raise ValueError("Evaluation dataset changed")
    save_json(args.output / "evaluation-result.json", {"status": "PASS_V3_POST_SEAL_NATIVE_ONNX_EVALUATION", "startedAt": started_at,
                                                      "finishedAt": now(), "selectedModelId": selection["selectedModelId"],
                                                      "selectionAvailable": selection["selectionAvailable"], "selectionSeal": seal_record,
                                                      "dataset": dataset, "models": results, "environment": core.environment(),
                                                      "selectionUnchanged": True, "noRetuningPerformed": True}, exclusive=True)
    print("PASS_V3_POST_SEAL_NATIVE_ONNX_EVALUATION", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--training-output", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--expected-manifest-sha", required=True)
    parser.add_argument("--output", type=Path, required=True)
    evaluate(parser.parse_args())
