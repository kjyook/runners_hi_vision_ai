"""Frozen TinyCLIP with four overlapping, label-independent regional views.

This is a development feature experiment, not a detector or readability rule.
Original full/ROI features and A outputs are copied, never recomputed or changed.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import math
from pathlib import Path
import time

import numpy as np
from PIL import Image, ImageOps

import encoder_features as encoder

REGIONS = (
    ('top-left', (0., 0., .6, .6)),
    ('top-right', (.4, 0., 1., .6)),
    ('bottom-left', (0., .4, .6, 1.)),
    ('bottom-right', (.4, .4, 1., 1.)),
)
DIMENSIONS = 1024 + 4 * 512


def regions(image):
    image = ImageOps.exif_transpose(image).convert('RGB')
    width, height = image.size
    if min(width, height) < 2:
        raise ValueError('Regional views require at least two pixels per axis')
    result = []
    for name, relative in REGIONS:
        box = tuple(math.floor(v * (width if axis % 2 == 0 else height))
                    for axis, v in enumerate(relative))
        if box[2] <= box[0] or box[3] <= box[1]:
            raise ValueError('Empty regional crop')
        result.append((name, box, image.crop(box)))
    return result


def pipeline():
    return {
        'kind': 'tinyclip-full-roi-plus-regional4-v1',
        'modelSha256': encoder.MODEL_SHA,
        'sourceFeaturePipeline': encoder.tiny_pipeline(),
        'preprocessing': {
            'source': encoder.preprocessing_contract(('full', 'roi')),
            'regionalViews': [{'name': name, 'normalizedBox': list(box)}
                              for name, box in REGIONS],
            'crop': 'Floor normalized box on EXIF-transposed RGB before resizing',
            'resizeAndNormalization': 'Same pinned CLIP letterbox and normalization as source',
            'order': ['full', 'roi', *[name for name, _ in REGIONS]],
            'perViewDimension': 512, 'afterConcatenationNormalization': 'none',
        },
        'regionalCodeSha256': encoder.sha(__file__),
    }


def run(source_cache, out, limit=None):
    out = encoder._new_output(out)
    started = time.monotonic()
    session = None
    try:
        cache = encoder.load_cache(source_cache)
        encoder.require_tiny(cache)
        count = encoder._count(cache['index']['rows'], limit)
        sources = encoder._merge_sources(cache['sources'], encoder.fixed_sources(), {
            str(Path(__file__).resolve()): encoder.sha(__file__),
            str(Path(encoder.__file__).resolve()): encoder.sha(encoder.__file__),
        })
        contract = pipeline()
        encoder.verify(sources)
        encoder.write(out/'before.json', {
            'sources': sources, 'sourceCache': str(cache['directory']),
            'samples': count, 'sourceSamples': len(cache['index']['rows']),
            'featurePipeline': contract, 'finalTest': False,
            'exposure': 'Existing development data; fixed spatial views add no new independent samples.',
        })
        resize, _ = encoder.load_preprocessing()
        session, runtime = encoder.create_session()
        output_rows, appended = [], []
        max_norm_error = 0.
        inference_seconds = 0.
        for i, original in enumerate(cache['index']['rows'][:count]):
            with Image.open(original['path']) as image:
                views = regions(image)
            embeddings, metadata = [], {}
            for name, box, crop in views:
                rgb = resize(np.asarray(crop, dtype=np.uint8))
                normalized = (rgb.astype(np.float64)/255. - encoder.MEAN)/encoder.STD
                tensor = normalized.transpose(2, 0, 1).astype(np.float32)[None].copy()
                t0 = time.monotonic()
                value = session.run(['image_embeds'], {'pixel_values': tensor})[0]
                elapsed = time.monotonic()-t0
                inference_seconds += elapsed
                if value.shape != (1, 512):
                    raise ValueError('Regional embedding must contain one 512-vector')
                max_norm_error = max(max_norm_error, encoder.validate_embeddings(value, 512))
                embeddings.append(value[0].copy())
                metadata[name] = {
                    'pixelBox': list(box), 'inputSha256': hashlib.sha256(tensor.tobytes()).hexdigest(),
                    'embeddingSha256': hashlib.sha256(value[0].tobytes()).hexdigest(),
                    'inferenceSeconds': elapsed,
                }
            appended.append(np.concatenate(embeddings))
            output_rows.append({**copy.deepcopy(original), 'index': i, 'regionalViews': metadata})
            if (i+1) % 128 == 0 or i+1 == count:
                print(json.dumps({'extracted': i+1, 'total': count,
                                  'seconds': round(time.monotonic()-started, 2)}), flush=True)
        del session
        session = None
        features = np.concatenate((cache['features'][:count], np.asarray(appended, np.float32)), axis=1)
        logits = cache['logits'][:count].copy()
        if features.shape != (count, DIMENSIONS) or not np.array_equal(features[:, :1024], cache['features'][:count]):
            raise ValueError('Original encoder prefix changed')
        encoder.validate_embeddings(features.reshape(-1, 512), 512)
        return encoder._finish(out, output_rows, features, logits, contract, sources, {
            'operation': 'append-four-regional-views', 'runtime': runtime,
            'inferenceCalls': count*4, 'inferenceSeconds': inference_seconds,
            'maxPerViewL2Error': max_norm_error, 'originalEncoderFeaturesUnchanged': True,
            'sessionReleasedBeforeCompletion': True, 'seconds': time.monotonic()-started,
        })
    except BaseException as error:
        if session is not None:
            del session
        encoder._failed(out, error)
        raise


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-cache', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--limit', type=int)
    args = parser.parse_args()
    run(args.source_cache, args.out, args.limit)
