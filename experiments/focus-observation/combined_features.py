"""Join frozen TinyCLIP and DINO caches for the same photographs, without inference."""
from __future__ import annotations

import argparse
import copy
from pathlib import Path
import time

import numpy as np

import dino_features as dino
import encoder_features as encoder

DIMENSIONS = 1024 + 1536


def combine(tiny, dense):
    encoder.require_tiny(tiny)
    contract = dense['index'].get('featurePipeline', {})
    if (dense['index']['featureDimension'] != 1536
            or contract != dino.pipeline(contract.get('runtimeVersions', {}))):
        raise ValueError('Expected exact frozen DINO CLS/patch full/ROI pipeline')
    count = len(tiny['index']['rows'])
    values = dense['features']
    if (values.shape != (count, 1536) or values.dtype != np.float32
            or not np.isfinite(values).all()
            or not np.allclose(np.linalg.norm(values.reshape(-1, 384).astype(np.float64), axis=1),
                               1., atol=1e-5, rtol=0)):
        raise ValueError('DINO shape/value/per-vector normalization mismatch')
    if (len(dense['index']['rows']) != count
            or not np.array_equal(tiny['logits'], dense['logits'])):
        raise ValueError('Source row count or original A logits differ')
    for left, right in zip(tiny['index']['rows'], dense['index']['rows']):
        if any(key not in right or value != right[key] for key, value in left.items()):
            raise ValueError('Source identity, order, original A or image metadata differ')
    features = np.concatenate((tiny['features'], values), axis=1)
    pipeline = {
        'kind': 'tinyclip-dinov3-full-roi-concat-v1',
        'sourcePipelines': [tiny['index']['featurePipeline'], contract],
        'order': ['TinyCLIP1024', 'DINOv3-CLS-patch1536'],
        'featureDimensions': [1024, 1536],
        'afterConcatenationNormalization': 'none',
        'combinationCodeSha256': encoder.sha(__file__),
    }
    return features, copy.deepcopy(dense['index']['rows']), pipeline


def run(tiny_cache, dino_cache, out):
    out = encoder._new_output(out)
    started = time.monotonic()
    try:
        tiny, dense = encoder.load_cache(tiny_cache), encoder.load_cache(dino_cache)
        features, rows, pipeline = combine(tiny, dense)
        sources = encoder._merge_sources(tiny['sources'], dense['sources'], {
            str(Path(__file__).resolve()): encoder.sha(__file__),
            str(Path(encoder.__file__).resolve()): encoder.sha(encoder.__file__),
            str(Path(dino.__file__).resolve()): encoder.sha(dino.__file__),
        })
        encoder.verify(sources)
        encoder.write(out/'before.json', {'sources': sources, 'featurePipeline': pipeline,
            'sourceCaches': [str(tiny['directory']), str(dense['directory'])],
            'samples': len(rows), 'finalTest': False,
            'exposure': 'Same exposed development photos; no additional independent samples.'})
        result = encoder._finish(out, rows, features, tiny['logits'].copy(), pipeline, sources, {
            'operation': 'concatenate-existing-frozen-features', 'inferenceCalls': 0,
            'sourceFeatureBlocksUnchanged': True, 'seconds': time.monotonic()-started})
        print({'samples': len(rows), 'dimensions': DIMENSIONS, 'inferenceCalls': 0}, flush=True)
        return result
    except BaseException as error:
        encoder._failed(out, error)
        raise


if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('--tiny-cache', type=Path, required=True)
    p.add_argument('--dino-cache', type=Path, required=True)
    p.add_argument('--out', type=Path, required=True)
    args = p.parse_args()
    run(args.tiny_cache, args.dino_cache, args.out)
