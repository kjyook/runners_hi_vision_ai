"""Download pinned public checkpoints and run random-tensor compatibility smoke."""

import argparse
import time
from pathlib import Path

import torch

from core import MODEL_NAMES, ImageClassifier, encoder, environment, export_onnx, make_head, save_json, set_seed


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, default=Path(".local/vision-classifiers-v1/training"))
    args = parser.parse_args()
    set_seed(20261012)
    results = []
    for model_name in MODEL_NAMES:
        start = time.perf_counter()
        backbone, feature_count, source = encoder(model_name, args.output / "cache")
        model = ImageClassifier(backbone, make_head(feature_count, "linear", 20261012), torch.zeros(feature_count), torch.ones(feature_count))
        reference = torch.rand(1, 3, 224, 224)
        with torch.inference_mode():
            logits = model(reference)
        if list(logits.shape) != [1, 4] or not bool(torch.isfinite(logits).all()):
            raise ValueError("Invalid smoke logits")
        exported = export_onnx(model, args.output / "smoke" / f"{model_name}-untrained-smoke.onnx", reference)
        row = {"architecture": model_name, "source": source, "randomTensorShape": list(reference.shape), "export": exported, "elapsedSeconds": time.perf_counter() - start, "qualityEvidence": False}
        results.append(row)
        save_json(args.output / "prepare-result.json", {"status": "PARTIAL", "models": results, "environment": environment(), "note": "Random-tensor compatibility only; no behavior training or image accuracy measurement."})
        print(f"PREPARED {model_name}: {exported['bytes']} bytes, max logit diff {exported['maxAbsLogitError']:.8g}", flush=True)
    save_json(args.output / "prepare-result.json", {"status": "PASS_RANDOM_TENSOR_COMPATIBILITY", "models": results, "environment": environment(), "note": "Random-tensor compatibility only; no behavior training or image accuracy measurement."})


if __name__ == "__main__":
    main()

