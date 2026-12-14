"""Keep coarse DINO patch locations instead of only a whole-view average.

This is a separate, offline research cache. The existing A model and DINO
global-feature extractor are never rewritten. Padding remains part of the
spatial grid and is described in the pipeline, not interpreted as a label.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
from pathlib import Path
import time

import numpy as np
from PIL import Image
import torch

import dino_features as dino
import encoder_features as encoder

GRID = 4
GLOBAL_DIMENSIONS = 1536
SPATIAL_DIMENSIONS = 2 * GRID * GRID * 384
DIMENSIONS = GLOBAL_DIMENSIONS + SPATIAL_DIMENSIONS
KIND = 'dinov3-small-global-spatial4x4-full-roi-v1'


def spatial_vectors(tokens, prefix_tokens=5):
    if (tokens.ndim != 3 or tokens.shape[1:] != (261, 384) or prefix_tokens != 5
            or not torch.isfinite(tokens).all()):
        raise ValueError('Expected finite 16x16 DINO patch grid and five prefix tokens')
    # [view, grid-row, patch-row, grid-col, patch-col, channel].
    # Average only the four by four patches inside each spatial cell.
    patches = tokens[:, prefix_tokens:].reshape(-1, GRID, 4, GRID, 4, 384)
    cells = patches.mean(dim=(2, 4)).reshape(-1, GRID * GRID, 384)
    norms = torch.linalg.vector_norm(cells, dim=2, keepdim=True)
    if (norms <= 1e-12).any():
        raise ValueError('Zero spatial cell norm')
    return cells / norms


def combine_views(tokens, prefix_tokens=5):
    if tokens.shape[:1] != (2,):
        raise ValueError('Exactly full and ROI views are required')
    global_values = dino.pool_tokens(tokens, prefix_tokens)
    cells = spatial_vectors(tokens, prefix_tokens)
    return torch.cat((global_values.reshape(-1), cells.reshape(-1))), global_values


def pipeline(versions):
    return {'kind': KIND, 'modelSha256': dino.MODEL_SHA, 'revision': dino.REVISION,
            'runtimeVersions': versions, 'globalPipeline': dino.pipeline(versions),
            'preprocessing': {'sameInputsAsGlobalPipeline': True,
                'patchGridPerView': [16, 16], 'spatialGridPerView': [GRID, GRID],
                'patchesPerCell': [4, 4], 'pooling': 'arithmetic mean within each cell',
                'excludedPrefixTokens': 5, 'cellOrder': 'row-major',
                'viewOrder': ['full', 'roi'], 'cellDimension': 384,
                'normalization': 'L2 each cell separately; none after concatenation',
                'letterboxPadding': 'Included in grid; no invented visibility mask',
                'columnRanges': [{'kind': 'global CLS/mean per full/ROI', 'start': 0, 'stop': GLOBAL_DIMENSIONS},
                                 {'kind': 'full spatial cells', 'start': GLOBAL_DIMENSIONS, 'stop': GLOBAL_DIMENSIONS+6144},
                                 {'kind': 'ROI spatial cells', 'start': GLOBAL_DIMENSIONS+6144, 'stop': DIMENSIONS}]},
            'featureCodeSha256': encoder.sha(__file__)}


def validate_spatial(cache):
    contract = cache['index'].get('featurePipeline', {})
    versions = contract.get('runtimeVersions', {})
    if (contract != pipeline(versions) or cache['index']['featureDimension'] != DIMENSIONS
            or cache['features'].shape[1] != DIMENSIONS):
        raise ValueError('Incompatible spatial feature contract')
    norms = np.linalg.norm(cache['features'].reshape(-1, 384).astype(np.float64), axis=1)
    if not np.allclose(norms, 1., atol=1e-5, rtol=0):
        raise ValueError('Invalid per-cell/global normalization')
    return versions


def run(source_cache, out, limit=None, reference_global=None):
    out = encoder._new_output(out)
    start = time.monotonic()
    model = None
    try:
        cache = encoder.load_cache(source_cache)
        encoder.require_tiny(cache)
        count = encoder._count(cache['index']['rows'], limit)
        reference = encoder.load_cache(reference_global) if reference_global is not None else None
        model, model_sources, versions = dino.load_model()
        if reference is not None and (reference['index'].get('featurePipeline') != dino.pipeline(versions)
                                      or reference['features'].shape[1] != GLOBAL_DIMENSIONS):
            raise ValueError('Reference must use the unchanged global DINO pipeline')
        frozen_state = dino.state_hash(model)
        sources = encoder._merge_sources(cache['sources'], model_sources,
            reference['sources'] if reference is not None else {},
            {str(Path(p).resolve()): encoder.sha(p) for p in (__file__, dino.__file__, encoder.__file__)})
        contract = pipeline(versions)
        encoder.write(out/'before.json', {'sources': sources, 'stateHash': frozen_state,
            'sourceCache': str(cache['directory']), 'referenceGlobal': str(reference['directory']) if reference else None,
            'samples': count, 'featurePipeline': contract, 'finalTest': False,
            'exposure': 'Previously exposed development images; no new labels or final-test evidence.'})
        rows, features = [], []
        reference_count, inference_seconds = 0, 0.
        for i, original in enumerate(cache['index']['rows'][:count]):
            with Image.open(original['path']) as image:
                inputs, pixels = dino.prepare_image(image)
            started = time.monotonic()
            with torch.inference_mode():
                tokens = model.forward_features(inputs)
                vector, global_values = combine_views(tokens, model.num_prefix_tokens)
            inference_seconds += time.monotonic()-started
            values = vector.numpy().copy()
            global_array = global_values.numpy().copy()
            if values.shape != (DIMENSIONS,) or not np.isfinite(values).all():
                raise ValueError('Invalid spatial feature vector')
            if reference is not None and i < len(reference['index']['rows']):
                prior = reference['index']['rows'][i]
                if (any(prior.get(k) != original.get(k) for k in
                        ('sampleId', 'sha256', 'aPredictions', 'fullInputSha256', 'roiInputSha256'))
                        or prior['dinoViews'] != pixels
                        or not np.array_equal(reference['features'][i], values[:GLOBAL_DIMENSIONS])
                        or not np.array_equal(reference['logits'][i], cache['logits'][i])):
                    raise ValueError('Previously computed global features/identity/A changed')
                reference_count += 1
            features.append(values)
            rows.append({**copy.deepcopy(original), 'index': i, 'dinoViews': pixels,
                'dinoEmbeddingSha256': hashlib.sha256(global_array.tobytes()).hexdigest(),
                'dinoSpatialEmbeddingSha256': hashlib.sha256(values.tobytes()).hexdigest()})
            if (i+1) % 128 == 0 or i+1 == count:
                print(json.dumps({'extracted': i+1, 'total': count,
                    'seconds': round(time.monotonic()-start, 2)}), flush=True)
        if dino.state_hash(model) != frozen_state:
            raise ValueError('Frozen DINO weights or buffers changed')
        del model
        model = None
        values = np.asarray(features, np.float32)
        validate_spatial({'index': {'featurePipeline': contract, 'featureDimension': DIMENSIONS}, 'features': values})
        return encoder._finish(out, rows, values, cache['logits'][:count].copy(), contract, sources, {
            'operation': 'dinov3-global-plus-spatial4x4', 'runtimeVersions': versions,
            'torchThreads': torch.get_num_threads(), 'device': 'cpu', 'inferenceViews': count*2,
            'inferenceSeconds': inference_seconds, 'seconds': time.monotonic()-start,
            'referenceGlobalRowsExactlyEqual': reference_count,
            'frozenDinoStateUnchanged': True, 'modelReleasedBeforeCompletion': True})
    except BaseException as error:
        if model is not None:
            del model
        encoder._failed(out, error)
        raise


def derive_global(source_cache, out):
    out = encoder._new_output(out)
    start = time.monotonic()
    try:
        cache = encoder.load_cache(source_cache)
        versions = validate_spatial(cache)
        rows = copy.deepcopy(cache['index']['rows'])
        for row in rows:
            row.pop('dinoSpatialEmbeddingSha256', None)
        values = cache['features'][:, :GLOBAL_DIMENSIONS].copy()
        sources = encoder._merge_sources(cache['sources'], {
            str(Path(p).resolve()): encoder.sha(p) for p in (__file__, dino.__file__)})
        contract = dino.pipeline(versions)
        encoder.write(out/'before.json', {'sources': sources, 'sourceCache': str(cache['directory']),
            'samples': len(rows), 'featurePipeline': contract, 'finalTest': False,
            'exposure': 'Same development rows; global block only, no new inference.'})
        return encoder._finish(out, rows, values, cache['logits'].copy(), contract, sources, {
            'operation': 'derive-unchanged-dino-global', 'inferenceCalls': 0,
            'globalBlockExactlyPreserved': True, 'seconds': time.monotonic()-start})
    except BaseException as error:
        encoder._failed(out, error)
        raise


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-cache', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--limit', type=int)
    parser.add_argument('--reference-global', type=Path)
    parser.add_argument('--derive-global', action='store_true')
    args = parser.parse_args()
    torch.set_num_threads(1)
    torch.set_num_interop_threads(1)
    if args.derive_global:
        if args.limit is not None or args.reference_global is not None:
            parser.error('derive-global does not accept limit or reference-global')
        derive_global(args.source_cache, args.out)
    else:
        run(args.source_cache, args.out, args.limit, args.reference_global)
