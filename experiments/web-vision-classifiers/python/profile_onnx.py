"""One native CPU ONNX session in a fresh process. Not browser/tablet memory."""

import argparse
import hashlib
import json
import os
import platform
import resource
import sys
import threading
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
import psutil


def peak_rss():
    value = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    return int(value if sys.platform == "darwin" else value * 1024)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--repeats", type=int, default=30)
    parser.add_argument("--threads", type=int, default=1)
    args = parser.parse_args()
    ort.disable_telemetry_events()
    process = psutil.Process(os.getpid())
    reference = np.load(args.input)
    if reference.dtype != np.float32 or list(reference.shape) != [1, 3, 224, 224]:
        raise ValueError("Expected normalized FP32 batch-1 validation input")
    before = process.memory_info().rss
    peak_before = peak_rss()
    peak_samples = [before]
    stop = threading.Event()

    def sample_memory():
        while not stop.wait(0.005):
            peak_samples.append(process.memory_info().rss)

    monitor = threading.Thread(target=sample_memory, daemon=True)
    monitor.start()
    options = ort.SessionOptions()
    options.intra_op_num_threads = args.threads
    options.inter_op_num_threads = 1
    start = time.perf_counter()
    session = ort.InferenceSession(str(args.model), sess_options=options, providers=["CPUExecutionProvider"])
    load_ms = (time.perf_counter() - start) * 1000
    after_prepare = process.memory_info().rss
    warmup_rows = []
    for _ in range(3):
        start = time.perf_counter()
        session.run(["logits"], {"images": reference})
        warmup_rows.append((time.perf_counter() - start) * 1000)
    after_warmup = process.memory_info().rss
    rows = []
    for _ in range(args.repeats):
        start = time.perf_counter()
        output = session.run(["logits"], {"images": reference})[0]
        rows.append((time.perf_counter() - start) * 1000)
    stop.set()
    monitor.join()
    result = {
        "model": {"path": str(args.model.resolve()), "bytes": args.model.stat().st_size, "sha256": hashlib.sha256(args.model.read_bytes()).hexdigest()},
        "input": {"path": str(args.input.resolve()), "tensorBytes": reference.nbytes, "sha256": hashlib.sha256(reference.tobytes()).hexdigest(), "selectionSplit": "validation"},
        "runtime": {"python": sys.version, "platform": platform.platform(), "onnxruntime": ort.__version__, "providers": session.get_providers(), "threads": args.threads},
        "timings": {"prepareMs": load_ms, "warmupMs": warmup_rows, "inferenceMs": rows, "p50Ms": float(np.percentile(rows, 50)), "p95Ms": float(np.percentile(rows, 95))},
        "memory": {"rssBeforeSessionBytes": before, "rssAfterPrepareBytes": after_prepare, "rssAfterWarmupBytes": after_warmup, "rssAfterRunsBytes": process.memory_info().rss, "sampledPeakRssBytes": max(peak_samples), "samplingIntervalMs": 5, "wholeProcessOsPeakRssBeforeSessionBytes": peak_before, "wholeProcessOsPeakRssAfterRunsBytes": peak_rss()},
        "lastOutputLogits": output.tolist(),
        "limitations": ["Fresh native Python process, one CPUExecutionProvider session", "Libraries/Python/input memory are included in RSS", "5ms RSS sampling can miss short allocations", "No image decoding/browser/page/runtime baseline measurement", "Not tablet or GPU-memory/battery measurement", "Repeated same input is speed evidence, not extra quality samples"],
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2) + "\n")
    print(f"PROFILE {args.model.name}: median={result['timings']['p50Ms']:.3f}ms, sampled peak RSS={max(peak_samples)} bytes", flush=True)


if __name__ == "__main__":
    main()
