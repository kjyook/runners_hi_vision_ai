"""Offline DINOv3 S/16 features; original A observations remain read-only.

Full and central ROI each contribute normalized CLS and mean patch vectors.
Register tokens are excluded from patch averaging. No remote code is loaded.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import importlib.metadata
import inspect
import json
import math
from pathlib import Path
import time

import numpy as np
from PIL import Image, ImageOps
import torch

import encoder_features as encoder

MODEL_DIR = encoder.BASE/'models/dinov3-small-v1'
MODEL_SHA = '2a1ec16ae28ffa07bc0ead0241ee7df9fc26451fe6f9f839b7b3afa0a906b040'
REVISION = '3bf4720a82ec2066db88137180ff1f83a675cef0'
MEAN = np.array([.485, .456, .406], np.float32)
STD = np.array([.229, .224, .225], np.float32)
SIZE = 256
DIMENSIONS = 1536


def prepare_image(image):
    image = ImageOps.exif_transpose(image).convert('RGB')
    width, height = image.size
    if min(width, height) < 2:
        raise ValueError('Image needs at least two pixels per axis')
    roi_box = (math.floor(.15*width), 0, math.floor(.85*width), height)
    if roi_box[2] <= roi_box[0]:
        raise ValueError('Empty ROI')
    tensors, metadata = [], {}
    for name, crop in (('full', image), ('roi', image.crop(roi_box))):
        scale = SIZE/max(crop.size)
        resized = tuple(max(1, math.floor(v*scale+.5)) for v in crop.size)
        pixels = crop.resize(resized, Image.Resampling.BICUBIC)
        left, top = (SIZE-resized[0])//2, (SIZE-resized[1])//2
        canvas = Image.new('RGB', (SIZE, SIZE), (114, 114, 114))
        canvas.paste(pixels, (left, top))
        rgb = np.asarray(canvas, dtype=np.float32)
        values = ((rgb/np.float32(255.)-MEAN)/STD).transpose(2, 0, 1).copy()
        tensors.append(values)
        metadata[name] = {'inputSha256': hashlib.sha256(values.tobytes()).hexdigest(),
                          'resize': list(resized), 'paddingTopLeft': [top, left]}
    return torch.from_numpy(np.stack(tensors)), {
        'decodedRgbSize': [width, height], 'roiPixelBox': list(roi_box), 'views': metadata}


def pool_tokens(tokens, prefix_tokens=5):
    if (tokens.ndim != 3 or tokens.shape[1:] != (261, 384) or prefix_tokens != 5
            or not torch.isfinite(tokens).all()):
        raise ValueError('Expected finite DINOv3 256px token grid with CLS and four registers')
    cls = tokens[:, 0]
    patches = tokens[:, prefix_tokens:].mean(1)
    result = []
    for value in (cls, patches):
        norm = torch.linalg.vector_norm(value, dim=1, keepdim=True)
        if (norm <= 1e-12).any():
            raise ValueError('Zero feature norm')
        result.append(value/norm)
    return torch.cat(result, 1)


def state_hash(model):
    h = hashlib.sha256()
    for name, value in sorted(model.state_dict().items()):
        h.update(name.encode())
        h.update(str((tuple(value.shape), value.dtype)).encode())
        h.update(value.detach().cpu().contiguous().reshape(-1).view(torch.uint8).numpy().tobytes())
    return h.hexdigest()


def load_model():
    import timm
    from safetensors.torch import load_file
    provenance = encoder.read(MODEL_DIR/'provenance.json')
    if provenance['revision'] != REVISION or provenance['files']['model.safetensors']['sha256'] != MODEL_SHA:
        raise ValueError('Unexpected DINO source revision')
    sources = {str(MODEL_DIR/name): value['sha256'] for name, value in provenance['files'].items()}
    sources[str(MODEL_DIR/'provenance.json')] = encoder.sha(MODEL_DIR/'provenance.json')
    encoder.verify(sources)
    versions = {name: importlib.metadata.version(name) for name in provenance['runtime']}
    if versions != provenance['runtime']:
        raise ValueError('Pinned DINO runtime versions changed')
    model = timm.create_model('vit_small_patch16_dinov3', pretrained=False, num_classes=0)
    model.load_state_dict(load_file(str(MODEL_DIR/'model.safetensors')), strict=True)
    model = model.cpu().eval().requires_grad_(False)
    if model.num_prefix_tokens != 5 or sum(p.numel() for p in model.parameters()) != 21586944:
        raise ValueError('DINO architecture mismatch')
    for module in (model, model.patch_embed, model.rope, model.blocks[0].attn):
        path = Path(inspect.getfile(type(module))).resolve()
        sources[str(path)] = encoder.sha(path)
    return model, sources, versions


def pipeline(versions):
    return {'kind': 'dinov3-small-cls-patch-full-roi-v1', 'modelSha256': MODEL_SHA,
            'revision': REVISION, 'runtimeVersions': versions,
            'preprocessing': {
                'decode': 'Pillow EXIF transpose then RGB', 'size': SIZE,
                'resize': 'Pillow bicubic letterbox; floor(v*scale+.5), centered floor padding',
                'paddingValue': 114, 'mean': MEAN.tolist(), 'std': STD.tolist(),
                'arithmetic': 'float32 RGB/255, normalize, NCHW',
                'roi': [.15, 0., .85, 1.], 'roiRounding': 'floor after EXIF transpose',
                'viewOrder': ['full', 'roi'], 'vectorOrderPerView': ['CLS', 'mean spatial patches'],
                'excludedPatchPrefixTokens': 5, 'dimensionPerVector': 384,
                'normalization': 'L2 separately per CLS/mean vector; none after concatenation',
                'deviationFromModelCard': 'Preserve full frame by letterbox instead of timm center crop; explicit candidate pipeline comparison, not isolated backbone causality.',
            }, 'featureCodeSha256': encoder.sha(__file__)}


def run(source_cache, out, limit=None):
    out = encoder._new_output(out)
    start = time.monotonic()
    model = None
    try:
        cache = encoder.load_cache(source_cache)
        encoder.require_tiny(cache)
        count = encoder._count(cache['index']['rows'], limit)
        model, model_sources, versions = load_model()
        frozen_state = state_hash(model)
        sources = encoder._merge_sources(cache['sources'], model_sources, {
            str(Path(__file__).resolve()): encoder.sha(__file__),
            str(Path(encoder.__file__).resolve()): encoder.sha(encoder.__file__),
        })
        contract = pipeline(versions)
        encoder.write(out/'before.json', {'sources': sources, 'stateHash': frozen_state,
            'sourceCache': str(cache['directory']), 'featurePipeline': contract, 'samples': count,
            'finalTest': False, 'exposure': 'Same previously exposed development images; no new final-test evidence.'})
        rows, features = [], []
        inference_seconds = 0.
        for i, original in enumerate(cache['index']['rows'][:count]):
            with Image.open(original['path']) as image:
                inputs, pixels = prepare_image(image)
            started = time.monotonic()
            with torch.inference_mode():
                tokens = model.forward_features(inputs)
                values = pool_tokens(tokens, model.num_prefix_tokens).numpy().copy()
            inference_seconds += time.monotonic()-started
            if values.shape != (2, 768) or not np.isfinite(values).all():
                raise ValueError('Unexpected DINO output')
            features.append(values.reshape(-1))
            rows.append({**copy.deepcopy(original), 'index': i, 'dinoViews': pixels,
                         'dinoEmbeddingSha256': hashlib.sha256(values.tobytes()).hexdigest()})
            if (i+1) % 128 == 0 or i+1 == count:
                print(json.dumps({'extracted': i+1, 'total': count,
                                  'seconds': round(time.monotonic()-start, 2)}), flush=True)
        if state_hash(model) != frozen_state:
            raise ValueError('Frozen DINO weights or buffers changed')
        del model
        model = None
        values = np.asarray(features, np.float32)
        if values.shape != (count, DIMENSIONS) or not np.allclose(
                np.linalg.norm(values.reshape(-1, 384).astype(np.float64), axis=1), 1., atol=1e-5, rtol=0):
            raise ValueError('Invalid DINO feature normalization')
        return encoder._finish(out, rows, values, cache['logits'][:count].copy(), contract, sources, {
            'operation': 'dinov3-small-frozen-cls-and-patch-mean', 'runtimeVersions': versions,
            'torchThreads': torch.get_num_threads(), 'device': 'cpu', 'inferenceViews': count*2,
            'inferenceSeconds': inference_seconds, 'seconds': time.monotonic()-start,
            'frozenDinoStateUnchanged': True, 'modelReleasedBeforeCompletion': True})
    except BaseException as error:
        if model is not None:
            del model
        encoder._failed(out, error)
        raise


if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('--source-cache', type=Path, required=True)
    p.add_argument('--out', type=Path, required=True)
    p.add_argument('--limit', type=int)
    args = p.parse_args()
    torch.set_num_threads(1)
    torch.set_num_interop_threads(1)
    run(args.source_cache, args.out, args.limit)
