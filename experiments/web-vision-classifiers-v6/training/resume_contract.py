"""Hash-pinned run2 inputs; only the unchanged train352/validation48 are readable."""

import json
from pathlib import Path

from contract import LOCAL, ORDER, ROOT, SEED, pinned, record, source_records, verify_record

RESUME = LOCAL / "resume-2026-10-13"
RUN1 = LOCAL / "training/run1"
PROTOCOL = RESUME / "protocol.json"
PROTOCOL_SHA = "eb76ef4a189462ff5406450b6a94cc5dc58834995008d81a22bb100ab8b4778f"
FILES = ["resume_contract.py", "resume_cache.py", "resume_trainers.py", "resume_fit.py",
         "test_resume_contract.py", "README_RESUME.md"]
PINS = {
    "selection": (RUN1 / "final-selection.json", "1fe473c14591dd358a6320d019d5d478d230bd40e7883b36ab8f945129c2b05b"),
    "selectionSeal": (RUN1 / "selection-seal.json", "cd48323084b96fbdc12f1cb63bd7dce2aeff0080a91ece5588f731adec9ae16b"),
    "warmstart": (RUN1 / "checkpoints/v6-t0-eff1.pt", "39a314d863c50a3a299502209c97d6a1abdd940c7f56821ca8b96eec1847f24b"),
    "manifest": (LOCAL / "dataset/trainval-manifest.json", "ed4d7a4fb5b38788f2e4ecbcea2482242d6314a2f96841dd9b79addf0aa17d9e"),
    "trainvalSeal": (LOCAL / "dataset/trainval-seal.json", "cf9ae812d19df1911c39bafbc598ea829dfa1847c2c23011c623f6bcec4de0dd"),
    "preflight": (RESUME / "verification/preflight.json", "534b3494e1e97a687e76dc414ecdad7e9bed78a16ffe7028d8706f6cb1ddec6b"),
    "cacheEvidence": (RUN1 / "cache-evidence.json", "f5293815ef0974ffa49205b77795004120e1e2a920fa1cd7133d81cdfae8af7f"),
    "cache": (RUN1 / "prefix-and-features.npz", "f7f5e300abe173d0b27d67004ffc403e5e2cef3af59cc2619b2f2bdf79f6aec0"),
    "decodedRgb": (RUN1 / "decoded-rgb-evidence.json", "73089ffb21847bdb42b3029dec139c5705876b8d6a46e36c0951690345d8de16"),
    "originalSourceFreeze": (LOCAL / "training/pre-fit-source-freeze-v2.json", "b8fe43d96c5f1a59ef1ae9e0c6157dd9148cbafdd04b4438dc4d882534c2b4c3"),
}


def resume_source_records():
    return {**source_records(), "v6Resume": [record(Path(__file__).with_name(name)) for name in FILES]}


def validate_numbers(protocol):
    training = protocol["training"]
    expected = {"optimizer": "AdamW", "tailLearningRate": 3e-6, "headLearningRate": 3e-5,
                "weightDecay": .01, "seed": SEED, "cpuThreads": 4, "batchSize": 16,
                "gradientClip": 1, "maxAdditionalEpochs": 60, "patience": 8,
                "minimumValidationLossDelta": 1e-5, "trainingLoopBudgetSeconds": 1800, "epochZeroEligible": True}
    if any(training.get(key) != value for key, value in expected.items()):
        raise ValueError("Resume numerical contract differs")
    data = protocol["dataset"]
    if (data["trainvalManifestSha256"] != PINS["manifest"][1] or data["trainvalSealSha256"] != PINS["trainvalSeal"][1]
            or data["trainOriginals"] != 352 or data["selectionValidationOriginals"] != 48
            or data["trainAugmentedRows"] != 1408 or data["heldoutUseDuringFittingOrSelection"] is not False):
        raise ValueError("Resume fitting data contract differs")
    if (protocol["warmstart"]["sha256"] != PINS["warmstart"][1] or protocol["warmstart"]["sourceBestEpoch"] != 35
            or protocol["warmstart"]["exactOptimizerContinuation"] is not False
            or protocol["candidateAndEvaluationPolicy"]["logicalSlots"] != ORDER
            or protocol["candidateAndEvaluationPolicy"]["newlyFittedSlots"] != ["T0"]):
        raise ValueError("Resume candidate/warmstart contract differs")
    return {"slot": "T0", "seed": SEED, "tailLearningRate": 3e-6, "headLearningRate": 3e-5,
            "weightDecay": .01, "batchSize": 16, "gradientClip": 1, "maxEpochs": 60,
            "patience": 8, "minDelta": 1e-5, "loopBudgetSeconds": 1800, "epochZeroEligible": True}


def validate_go(go, freeze_sha):
    if (go.get("trainingAuthorized") is not True or go.get("heldoutInferenceAuthorized") is not False
            or go.get("resumeProtocolSha256") != PROTOCOL_SHA or go.get("sourceFreezeSha256") != freeze_sha):
        raise ValueError("Exact source/protocol training-only internal GO required")


def read_inputs(args):
    go_record = pinned(args.fit_go, args.expected_fit_go_sha)
    validate_go(json.loads(args.fit_go.read_text()), args.expected_source_freeze_sha)
    protocol_record = pinned(PROTOCOL, PROTOCOL_SHA)
    protocol = json.loads(PROTOCOL.read_text())
    config = validate_numbers(protocol)
    records = {key: pinned(path, sha) for key, (path, sha) in PINS.items()}
    original_freeze = json.loads(Path(records["originalSourceFreeze"]["path"]).read_text())
    if original_freeze["sourceRecords"] != source_records():
        raise ValueError("Original frozen fitting sources changed")
    sources = resume_source_records()
    freeze_record = pinned(args.source_freeze, args.expected_source_freeze_sha)
    freeze = json.loads(args.source_freeze.read_text())
    if (freeze.get("status") != "FROZEN_V6_RESUME_SOURCE_BEFORE_FIT" or freeze.get("trainingPerformed") is not False
            or freeze.get("sourceRecords") != sources or freeze.get("resumeProtocol") != protocol_record):
        raise ValueError("Resume source freeze differs")
    verify_record(freeze["unitEvidence"])
    preflight = json.loads(Path(records["preflight"]["path"]).read_text())
    if not str(preflight.get("status", "")).startswith("PASS") or preflight.get("failures") or preflight.get("requiredCorrections"):
        raise ValueError("Resume preflight is not PASS")
    selection = json.loads(Path(records["selection"]["path"]).read_text())
    seal = json.loads(Path(records["selectionSeal"]["path"]).read_text())
    if (seal["selection"] != records["selection"] or selection["manifest"] != records["manifest"]
            or selection["trainvalSeal"] != records["trainvalSeal"] or selection["sourceRecords"] != source_records()
            or selection["heldoutManifestRead"] is not False or selection["heldoutInferencePerformed"] is not False):
        raise ValueError("Run1 selection or fitting identity differs")
    candidates = []
    for item in selection["candidateRecords"]:
        candidate = json.loads(Path(verify_record(item)["path"]).read_text())
        for key in ["checkpoint", "onnx", "validationReference", "validationReferenceJson"]:
            verify_record(candidate[key])
        candidates.append(candidate)
    if [candidate["slot"] for candidate in candidates] != ORDER or candidates[-1]["checkpoint"] != records["warmstart"]:
        raise ValueError("Expected seven preserved run1 candidates and exact T0 best35")
    for key in ["protocol", "numericalProtocol", "definitions", "parityCriteria", "modelManifest"]:
        verify_record(selection[key])
    if json.loads(Path(selection["modelManifest"]["path"]).read_text()) != {"schemaVersion": 1, "models": selection["allModels"]}:
        raise ValueError("Run1 export/selection mirror differs")
    return {"parentAuthorization": go_record, "resumeProtocol": protocol_record, "sourceFreeze": freeze_record,
            "sourceRecords": sources, "unitEvidence": freeze["unitEvidence"], "records": records}, selection, candidates, config
