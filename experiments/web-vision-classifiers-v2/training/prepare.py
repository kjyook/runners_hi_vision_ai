"""Read-only cache and fixed-shape ONNX smoke, without research photos or fitting."""

import sys
import time
from pathlib import Path

sys.dont_write_bytecode = True
import torch

from core import MODEL_IDS, MODEL_NAMES, ROOT, ImageClassifier, encoder, environment, export_onnx, file_record, make_head, now, save_json, set_seed


def main():
    output = ROOT / ".local/vision-classifiers-v2/training/prepare"
    set_seed(20261012)
    results = []
    for name in MODEL_NAMES:
        backbone, features, source = encoder(name)
        before = source["lockFile"]
        for views in [1, 2]:
            started = time.perf_counter()
            model = ImageClassifier(backbone, make_head(features * views, 20261012), torch.zeros(features * views), torch.ones(features * views), views).eval()
            exported = export_onnx(model, output / f"{MODEL_IDS[name]}-{views}view-smoke.onnx", torch.rand(views, 3, 224, 224))
            results.append({"architecture": name, "viewCount": views, "encoderProvenance": source, "export": exported,
                            "elapsedSeconds": time.perf_counter() - started, "qualityEvidence": False})
            print(f"PREPARED {name}/{views}view: {exported['bytes']} bytes, max logit error={exported['maxAbsLogitError']:.8g}", flush=True)
        if file_record(before["path"]) != before:
            raise ValueError("v1 cache lock was changed")
    save_json(output / "prepare-result.json", {"status": "PASS_OFFLINE_RANDOM_TENSOR_COMPATIBILITY", "finishedAt": now(),
                                              "models": results, "environment": environment(),
                                              "v1WeightLocksUnchanged": True, "trainingPerformed": False, "researchPhotosRead": False})


if __name__ == "__main__":
    main()
