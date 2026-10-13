"""Pinned TinyCLIP visual-only, fixed-caption and train-only head experiments.

The complete public checkpoint runs locally to encode pre-fixed text once. Only
the visual graph plus a fixed four-output projection is shipped to the browser.
Neither caption selection nor model selection uses held-out behavior labels.
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnx import TensorProto, helper, numpy_helper
from PIL import Image, ImageEnhance, ImageOps
from tokenizers import Tokenizer

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "python"))
from core import (AXES, bilinear_letterbox_rgb, choose_thresholds, environment,
                  file_record, metrics, prediction_rows, read_manifest,
                  save_json, set_seed)
from train import train_head

PREPROCESS = {
    "size": 224, "paddingValue": 114, "resize": "letterbox",
    "interpolation": "bilinear", "mean": [0.48145466, 0.4578275, 0.40821073],
    "std": [0.26862954, 0.26130258, 0.27577711],
    "note": "Whole-scene protocol fixed before inference; differs from original center-crop/bicubic.",
}
PROMPTS = {
    "person_visible": {
        "yes": ["a photo of a person sitting at a study desk.", "a photo of a student seated at a desk."],
        "no": ["a photo of an empty study cubicle with an unoccupied chair.", "a photo of an empty desk with nobody there."],
    },
    "head_down": {
        "yes": ["a photo of a seated person with their head bowed down toward the desk.", "a photo of a person leaning their head down toward papers."],
        "no": ["a photo of a seated person with their head upright looking forward.", "a photo of a person with their head upright looking to the side."],
    },
    "phone_interaction": {
        "yes": ["a photo of a person holding and using a smartphone with their hands.", "a photo of a person tapping a cell phone held in their hand."],
        "no": ["a photo of a person whose hands are away from an unused phone on a desk.", "a photo of a person reading a book or writing on paper without using a phone."],
    },
    "reading_or_writing": {
        "yes": ["a photo of a student actively reading an open book.", "a photo of a student writing with a pen on a notebook."],
        "no": ["a photo of a person using a phone with a book lying ignored nearby.", "a photo of a person resting or looking away from a closed book."],
    },
}


def input_array(path: Path, augmentation=0):
    with Image.open(path) as original:
        image = ImageOps.exif_transpose(original).convert("RGB")
    if augmentation in (1, 3):
        image = ImageOps.mirror(image)
    if augmentation in (2, 3):
        image = ImageEnhance.Brightness(image).enhance(0.9 if augmentation == 2 else 1.1)
    rgb = bilinear_letterbox_rgb(np.asarray(image, dtype=np.uint8))
    normalized = (rgb.astype(np.float64) / 255.0 - np.array(PREPROCESS["mean"])) / np.array(PREPROCESS["std"])
    return normalized.transpose(2, 0, 1).astype(np.float32)[None].copy()


def session(path):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    return ort.InferenceSession(str(path), sess_options=options, providers=["CPUExecutionProvider"])


def fixed_image_shape(graph, output_name):
    for inp in graph.graph.input:
        if inp.name != "pixel_values":
            raise ValueError(f"Unexpected pruned input {inp.name}")
        for dimension, value in zip(inp.type.tensor_type.shape.dim, [1, 3, 224, 224]):
            dimension.ClearField("dim_param")
            dimension.dim_value = value
    del graph.graph.output[:]
    graph.graph.output.append(helper.make_tensor_value_info(output_name, TensorProto.FLOAT, [1, 4]))


def graph_with_head(visual_graph, head, mean, scale):
    graph = copy.deepcopy(visual_graph)
    graph.graph.initializer.extend([
        numpy_helper.from_array(mean.astype(np.float32), "behavior_feature_mean"),
        numpy_helper.from_array(scale.astype(np.float32), "behavior_feature_scale"),
    ])
    graph.graph.node.extend([
        helper.make_node("Sub", ["image_embeds", "behavior_feature_mean"], ["behavior_centered"]),
        helper.make_node("Div", ["behavior_centered", "behavior_feature_scale"], ["behavior_normalized"]),
    ])
    layers = [head] if isinstance(head, torch.nn.Linear) else list(head)
    current = "behavior_normalized"
    for index, layer in enumerate(layers):
        output = "logits" if index == len(layers) - 1 else f"behavior_layer_{index}"
        if isinstance(layer, torch.nn.Linear):
            weight, bias = f"behavior_weight_{index}", f"behavior_bias_{index}"
            graph.graph.initializer.extend([
                numpy_helper.from_array(layer.weight.detach().numpy().T.copy(), weight),
                numpy_helper.from_array(layer.bias.detach().numpy().copy(), bias),
            ])
            intermediate = f"behavior_matmul_{index}"
            graph.graph.node.extend([
                helper.make_node("MatMul", [current, weight], [intermediate]),
                helper.make_node("Add", [intermediate, bias], [output]),
            ])
        elif isinstance(layer, torch.nn.ReLU):
            graph.graph.node.append(helper.make_node("Relu", [current], [output]))
        else:
            raise ValueError(f"Unsupported head layer {layer}")
        current = output
    fixed_image_shape(graph, "logits")
    return graph


def save_graph(graph, path):
    onnx.checker.check_model(graph)
    if any(x.data_location == TensorProto.EXTERNAL for x in graph.graph.initializer):
        raise ValueError("Expected standalone graph")
    onnx.save(graph, str(path))
    return file_record(path)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[3])
    parser.add_argument("--seed", type=int, default=20261012)
    args = parser.parse_args()
    root = args.root.resolve()
    work = root / ".local/vision-classifiers-v1/clip"
    cache, export = work / "cache", work / "export"
    export.mkdir(parents=True, exist_ok=True)
    ort.disable_telemetry_events()
    set_seed(args.seed)
    started = datetime.now(timezone.utc).isoformat()
    manifest_path = root / ".local/vision-classifiers-v1/dataset/manifest.json"
    dataset, samples, evidence = read_manifest(manifest_path)
    protocol = {
        "frozenAt": started, "prompts": PROMPTS, "axes": AXES,
        "preprocess": PREPROCESS, "zeroShotThresholds": {axis: 0.5 for axis in AXES},
        "zeroShotSelection": "No fitting or threshold selection; average two captions per class, compare class mean logits.",
        "headSelection": "linear and 128-hidden MLP; validation loss only; fixed 400 epochs maximum/patience50",
        "seed": args.seed, "datasetManifest": evidence["manifest"],
        "source": file_record(Path(__file__)),
    }
    frozen_path = work / "frozen-protocol.json"
    if frozen_path.exists():
        raise ValueError("Protocol already exists; preserve it and start a new experiment version for reruns.")
    save_json(frozen_path, protocol)
    print("FROZEN_PROMPTS_AND_SELECTION", flush=True)

    receipts = json.loads((work / "asset-receipts.json").read_text())
    full_path = cache / "onnx/model.onnx"
    graph = onnx.load(str(full_path))
    scalar = next(numpy_helper.to_array(x) for x in graph.graph.initializer if x.name == "/Cast_1_output_0")
    temperature = float(scalar)
    if not 1 <= temperature <= 1000:
        raise ValueError("Invalid original temperature")
    tokenizer = Tokenizer.from_file(str(cache / "tokenizer.json"))
    tokenizer.enable_truncation(max_length=77)
    tokenizer.enable_padding(length=77, pad_id=49407, pad_token="<|endoftext|>")
    captions = [text for axis in AXES for label in ["yes", "no"] for text in PROMPTS[axis][label]]
    encoded = tokenizer.encode_batch(captions)
    ids = np.array([x.ids for x in encoded], dtype=np.int64)
    mask = np.array([x.attention_mask for x in encoded], dtype=np.int64)
    if ids.shape != (16, 77) or not np.all(ids[:, 0] == 49406):
        raise ValueError("Tokenizer BOS/shape contract")
    for row, attention in zip(ids, mask):
        if row[int(attention.sum()) - 1] != 49407:
            raise ValueError("Tokenizer EOS contract")
    complete = session(full_path)
    smoke = np.zeros((1, 3, 224, 224), dtype=np.float32)
    original_logits, text_embeds, image_embeds = complete.run(
        ["logits_per_image", "text_embeds", "image_embeds"],
        {"input_ids": ids, "attention_mask": mask, "pixel_values": smoke},
    )
    matrix = np.stack([
        (text_embeds[i * 4:i * 4 + 2].mean(0) - text_embeds[i * 4 + 2:i * 4 + 4].mean(0)) * temperature
        for i in range(4)
    ], axis=1).astype(np.float32)
    np.savez_compressed(work / "fixed-caption-embeddings.npz", token_ids=ids, attention_mask=mask,
                        text_embeds=text_embeds, projection=matrix)
    visual_path = export / "tinyclip-visual-embedding.onnx"
    onnx.utils.extract_model(str(full_path), str(visual_path), ["pixel_values"], ["image_embeds"])
    visual_graph = onnx.load(str(visual_path))
    visual = session(visual_path)
    pruned_smoke = visual.run(["image_embeds"], {"pixel_values": smoke})[0]
    if not np.allclose(image_embeds, pruned_smoke, atol=1e-5, rtol=1e-5):
        raise ValueError("Original/pruned visual embedding mismatch")
    zero_graph = copy.deepcopy(visual_graph)
    zero_graph.graph.initializer.append(numpy_helper.from_array(matrix, "behavior_fixed_caption_projection"))
    zero_graph.graph.node.append(helper.make_node("MatMul", ["image_embeds", "behavior_fixed_caption_projection"], ["logits"]))
    fixed_image_shape(zero_graph, "logits")
    zero_id = "tinyclip-vit8m16-zero-shot-fp32"
    zero_record = save_graph(zero_graph, export / f"{zero_id}.onnx")
    zero = session(Path(zero_record["path"]))
    zero_smoke = zero.run(["logits"], {"pixel_values": smoke})[0]
    expected_smoke = np.array([[original_logits[0, i * 4:i * 4 + 2].mean() - original_logits[0, i * 4 + 2:i * 4 + 4].mean() for i in range(4)]])
    if not np.allclose(zero_smoke, expected_smoke, atol=1e-4, rtol=1e-4):
        raise ValueError("Original caption mean-logit/fixed projection mismatch")
    del complete
    provenance = {
        "architecture": "TinyCLIP ViT-8M-16 visual branch", "license": "MIT (author and converter model cards)",
        "authorRepo": "wkcn/TinyCLIP-ViT-8M-16-Text-3M-YFCC15M",
        "authorRevision": "a2a8c6eaa2549ad66eb7c31b85022bf58273a26c",
        "converterRepo": "onnx-community/TinyCLIP-ViT-8M-16-Text-3M-YFCC15M-ONNX",
        "converterRevision": "9463a9c508a344c837ffefe9d724f3827bf2dc79",
        "fullDownloadedGraph": file_record(full_path), "visualOnlyEmbeddingGraph": file_record(visual_path),
        "initializerElementCountVisualIncludingConstants": sum(int(np.prod(x.dims)) for x in visual_graph.graph.initializer),
        "frozenProtocol": file_record(frozen_path), "originalLogitScale": temperature,
        "originalVsPrunedSmokeMaxAbs": float(np.max(np.abs(pruned_smoke - image_embeds))),
        "originalVsFixedProjectionSmokeMaxAbs": float(np.max(np.abs(zero_smoke - expected_smoke))),
        "downloadReceiptFile": file_record(work / "asset-receipts.json"),
        "modelNameCaution": "Full 8M/3M checkpoint also contains text embedding lookup; browser ships no text tower/tokenizer.",
    }

    all_features, input_rows, extraction_timing = [], [], []
    for sample in samples:
        started_perf = time.perf_counter()
        inp = input_array(Path(sample["path"]))
        preprocess_ms = (time.perf_counter() - started_perf) * 1000
        started_perf = time.perf_counter()
        all_features.append(visual.run(["image_embeds"], {"pixel_values": inp})[0][0])
        extraction_timing.append({"sampleId": sample["sampleId"], "preprocessMs": preprocess_ms,
                                  "encoderMs": (time.perf_counter() - started_perf) * 1000})
        input_rows.append({"sampleId": sample["sampleId"], "shape": list(inp.shape),
                           "inputSha256": hashlib.sha256(inp.tobytes()).hexdigest()})
    all_features = np.array(all_features, dtype=np.float32)
    train_samples = [sample for sample in samples if sample["split"] == "train"]
    validation_samples = [sample for sample in samples if sample["split"] == "validation"]
    train_features, repeated_train = [], []
    for augmentation in [0, 1, 2, 3]:
        for sample in train_samples:
            if augmentation == 0:
                feature = all_features[samples.index(sample)]
            else:
                feature = visual.run(["image_embeds"], {"pixel_values": input_array(Path(sample["path"]), augmentation)})[0][0]
            train_features.append(feature)
            repeated_train.append(sample)
    train_features = np.array(train_features, dtype=np.float32)
    train_mean, train_scale = train_features.mean(0), train_features.std(0).clip(min=1e-5)
    features = torch.from_numpy((all_features - train_mean) / train_scale)
    train_normalized = torch.from_numpy((train_features - train_mean) / train_scale)
    validation_normalized = features[[i for i, sample in enumerate(samples) if sample["split"] == "validation"]]
    candidates = []
    for kind in ["linear", "mlp"]:
        head, baseline, training = train_head(train_normalized, repeated_train, validation_normalized,
                                             validation_samples, kind, args.seed, 400, 50)
        with torch.inference_mode():
            val_logits = head(validation_normalized).numpy()
        thresholds, calibration = choose_thresholds(val_logits, validation_samples)
        candidates.append({"kind": kind, "head": head, "training": training,
                           "thresholds": thresholds, "calibration": calibration})
    selected = min(candidates, key=lambda x: x["training"]["bestValidationLoss"])
    learned_id = f"tinyclip-vit8m16-{selected['kind']}-fp32"
    selection = {
        "frozenAt": datetime.now(timezone.utc).isoformat(), "selectionSplit": "validation",
        "criterion": "lowest best validation loss", "selectedModelId": learned_id,
        "candidates": [{k: v for k, v in c.items() if k != "head"} for c in candidates],
        "trainSamples": [s["sampleId"] for s in train_samples],
        "validationSamples": [s["sampleId"] for s in validation_samples],
        "normalizationFitSplit": "train original and train-only mirror/brightness augmentation",
        "datasetManifest": evidence["manifest"],
    }
    save_json(work / "frozen-selection.json", selection)
    learned_record = save_graph(graph_with_head(visual_graph, selected["head"], train_mean, train_scale), export / f"{learned_id}.onnx")
    torch.save({"head": selected["head"].state_dict(), "trainMean": train_mean,
                "trainScale": train_scale, "selection": selection}, work / "selected-head.pt")
    np.savez_compressed(work / "features.npz", features=all_features,
                        sample_ids=np.array([s["sampleId"] for s in samples]), train_mean=train_mean, train_scale=train_scale)
    entries, model_results = [], []
    for model_id, record, thresholds, calibration in [
        (zero_id, zero_record, {a: 0.5 for a in AXES}, {"split": None, "fitting": False, "method": "pre-fixed-zero-shot-threshold",
              "protocol": file_record(frozen_path), "note": "Relative caption similarity; not a calibrated behavior probability."}),
        (learned_id, learned_record, selected["thresholds"], {"split": "validation", "method": "axis-wise balanced-accuracy threshold grid",
              "details": selected["calibration"], "selection": file_record(work / "frozen-selection.json")}),
    ]:
        sess = zero if model_id == zero_id else session(Path(record["path"]))
        logits, reference_timing = [], []
        for sample in samples:
            inp = input_array(Path(sample["path"]))
            begin = time.perf_counter()
            logits.append(sess.run(["logits"], {"pixel_values": inp})[0][0])
            reference_timing.append({"sampleId": sample["sampleId"], "modelMs": (time.perf_counter() - begin) * 1000})
        logits = np.asarray(logits, dtype=np.float32)
        with torch.inference_mode():
            expected = all_features @ matrix if model_id == zero_id else selected["head"](features).numpy()
        difference = float(np.max(np.abs(logits - expected)))
        if not np.allclose(logits, expected, atol=1e-4, rtol=1e-4):
            raise ValueError(f"Composed graph mismatch for {model_id}: {difference}")
        rows = prediction_rows(logits, samples, model_id, "reference", thresholds)
        for row, inp_row in zip(rows, input_rows):
            row["inputSha256"] = inp_row["inputSha256"]
        split_metrics = {}
        for split in sorted({s["split"] for s in samples}):
            indices = [i for i, s in enumerate(samples) if s["split"] == split]
            split_metrics[split] = metrics(logits[indices], [samples[i] for i in indices], thresholds)
        reference_path = work / f"{model_id}-reference.json"
        save_json(reference_path, {"modelId": model_id, "inputRows": input_rows, "rows": rows,
                                   "maxAbsComposedGraphError": difference, "timing": reference_timing})
        entry = {
            "modelId": model_id, "inputKind": "image", "onnx": record,
            "inputName": "pixel_values", "outputName": "logits", "inputShape": [1, 3, 224, 224],
            "axes": AXES, "preprocess": PREPROCESS, "thresholds": thresholds, "abstention": None,
            "calibration": calibration, "metadata": {"provenance": provenance, "reference": file_record(reference_path),
               "mode": "zero-shot fixed captions" if model_id == zero_id else "frozen pretrained encoder + trained behavior head",
               "headParameterCount": 2048 if model_id == zero_id else selected["training"]["headParameterCount"],
               "note": "Fixed caption projection includes four 512-dimensional differences; no text model runs in browser."},
        }
        entries.append(entry)
        model_results.append({"modelId": model_id, "metricsBySplit": split_metrics,
                              "maxAbsComposedGraphError": difference, "onnx": record,
                              "reference": file_record(reference_path)})
        print(f"EXPORTED {model_id} {record['bytes']} bytes", flush=True)
    _, _, end_evidence = read_manifest(manifest_path)
    if evidence != end_evidence:
        raise ValueError("Dataset changed")
    save_json(export / "manifest.json", {"schemaVersion": 1, "models": entries})
    save_json(work / "result.json", {"status": "PASS_NATIVE_ONLY", "startedAt": started,
              "completedAt": datetime.now(timezone.utc).isoformat(), "source": file_record(Path(__file__)),
              "dataset": evidence, "datasetUnchanged": True, "provenance": provenance,
              "models": model_results, "selection": selection, "environment": environment(),
              "nativeEncodingTimings": extraction_timing,
              "limitations": ["No actual tablet measurements", "Native success is not browser compatibility",
                 "Small synthetic training set, one synthetic held-out scene group", "No behavior-specific abstention",
                 "Caption-based sigmoid scores are not validated probabilities", "External labels not used for selection"]})
    print("PASS_NATIVE_TINYCLIP", flush=True)


if __name__ == "__main__":
    main()
