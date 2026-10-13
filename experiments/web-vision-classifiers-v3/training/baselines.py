"""Use fixed v2 Mobile/EfficientNet models and thresholds on v3 new test48."""

import argparse
import json
import sys
from pathlib import Path

sys.dont_write_bytecode = True
from contract import EVALUATION_SPLITS, assert_eval_disjoint, now, record, save_json, validate_evaluation_roles, verify_record
from runtime import evaluate_entries, verify_selection


def evaluate_baselines(args):
    v3_selection, v3_seal = verify_selection(args.training_output)
    v2_selection_record = v3_selection["v2Selection"]
    verify_record(v2_selection_record)
    v2_selection = json.loads(Path(v2_selection_record["path"]).read_text())
    if args.output.exists():
        raise ValueError("Use a new baseline evaluation directory")
    from shared import core
    core.set_seed(20261012)
    _, all_samples, dataset = core.read_manifest(args.manifest, EVALUATION_SPLITS)
    if dataset["manifest"]["sha256"] != args.expected_manifest_sha:
        raise ValueError("Heldout manifest SHA differs")
    validate_evaluation_roles(all_samples)
    assert_eval_disjoint(all_samples, dataset["imageRecords"], v3_selection)
    samples = [sample for sample in all_samples if sample.get("evaluationRole") == "test"]
    if len(samples) != 48:
        raise ValueError("Expected v3 new test48 only")
    ids = {"mobilenetv3-small-v2-1view", "efficientnet-b0-v2-1view"}
    entries = [entry for entry in v2_selection["allModels"] if entry["modelId"] in ids]
    if len(entries) != 2:
        raise ValueError("Missing fixed v2 baselines")
    args.output.mkdir(parents=True)
    started_at = now()
    save_json(args.output / "baseline-start.json", {"startedAt": started_at, "v3SelectionSeal": v3_seal,
                                                  "v2Selection": v2_selection_record, "dataset": dataset,
                                                  "sampleIds": [sample["sampleId"] for sample in samples],
                                                  "thresholdPolicy": "identical sealed v2 thresholds; no fitting"}, exclusive=True)
    results = evaluate_entries(entries, v2_selection["allCheckpoints"], samples, args.output, v3_selection["parityPolicy"],
                               {"kind": "immutable-v2-baseline", "v2Selection": v2_selection_record, "v3SelectionSeal": v3_seal})
    verify_selection(args.training_output)
    verify_record(v2_selection_record)
    verify_record(v3_seal)
    _, _, after_dataset = core.read_manifest(args.manifest, EVALUATION_SPLITS)
    if after_dataset != dataset:
        raise ValueError("Baseline dataset changed")
    save_json(args.output / "baseline-result.json", {"status": "PASS_FIXED_V2_BASELINES_ON_V3_TEST48", "startedAt": started_at,
                                                    "finishedAt": now(), "v3SelectionSeal": v3_seal, "v2Selection": v2_selection_record,
                                                    "dataset": dataset, "sampleIds": [sample["sampleId"] for sample in samples],
                                                    "models": results, "environment": core.environment(), "noRetuningPerformed": True}, exclusive=True)
    print("PASS_FIXED_V2_BASELINES_ON_V3_TEST48", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--training-output", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--expected-manifest-sha", required=True)
    parser.add_argument("--output", type=Path, required=True)
    evaluate_baselines(parser.parse_args())
