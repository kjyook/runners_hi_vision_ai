"""Report all required camera conditions, including missing/underlabelled ones.

Only explicit reviewed tags and visibility labels establish membership. Presence
of a book, face occlusion or a background person does not imply another condition
without its evidence. This is a development sidecar, never a final quality gate.
"""
from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path

import numpy as np

from features import read, sha, verify_unchanged, write
from train import CLASSES, metrics, predictions

ALIASES = {
    'face_only': {'face_only', 'face_and_shoulders_only'},
    'head_or_eyes_out_of_frame': {'head_or_eyes_out_of_frame', 'head_out_of_frame', 'eyes_out_of_frame'},
    'hands_or_materials_only': {'hands_or_materials_only', 'hands_and_desk_only', 'hands_only', 'hands_only_writing'},
    'torso_or_back_only': {'torso_or_back_only', 'torso_only', 'back_only'},
    'eye_occlusion': {'eye_occlusion', 'cap_eye_occlusion', 'eye_occlusion_cap', 'eyes_occluded'},
    'hands_or_book_out_of_frame': {'hands_or_book_out_of_frame', 'hands_out_of_frame', 'book_out_of_frame'},
    'foreground_partial_with_background_person': {'foreground_partial_with_background_person'},
    'empty_seat': {'empty_seat', 'empty_target_seat'},
    'low_light_or_blur': {'low_light_or_blur', 'low_light', 'lowlight', 'blur', 'blurred'},
    'ordinary_upper_body': {'ordinary_upper_body', 'upper_body_and_desk'},
}
PARTIAL = set(ALIASES) - {'empty_seat', 'low_light_or_blur', 'ordinary_upper_body'}


def classify(review):
    tags = set(review.get('partialBodyConditions', []))
    found = {name for name, aliases in ALIASES.items() if aliases & tags}
    visibility = review.get('visibility', {})
    if visibility.get('eyes') == 'occluded':
        found.add('eye_occlusion')
    if visibility.get('eyes') == 'out_of_frame':
        found.add('head_or_eyes_out_of_frame')
    if any(visibility.get(part) == 'out_of_frame' for part in ('hands', 'book')):
        found.add('hands_or_book_out_of_frame')
    if 'empty_seat' in found or review.get('applicable') is False:
        # The empty target has no partial body/eyes; a distant person is not it.
        found.difference_update(PARTIAL)
    elif 'background_person' in tags and found & PARTIAL:
        found.add('foreground_partial_with_background_person')
    known_aliases = set().union(*ALIASES.values()) | {'background_person'}
    return found, tags-known_aliases


def summarize(rows):
    """rows carry fixed probabilities, final decisions, reviewed truth and scope."""
    groups = {name: [] for name in ALIASES}
    partial, unclassified, unmapped = [], [], Counter()
    for i, row in enumerate(rows):
        found, other = classify(row['review'])
        unmapped.update(other)
        if not found:
            unclassified.append(row['sampleId'])
        for name in found:
            groups[name].append(i)
        if found & PARTIAL:
            partial.append(i)
    groups['partial_body_union'] = partial
    p = np.asarray([r['probabilities'] for r in rows], dtype=np.float64).reshape(-1, 3)
    if (not np.isfinite(p).all() or (p < 0).any()
            or not np.allclose(p.sum(1), 1., atol=1e-5, rtol=0)):
        raise ValueError('Invalid saved probabilities')
    truth = np.array([CLASSES.index(r['truth']) for r in rows], dtype=np.int64)
    saved = np.array([CLASSES.index(r['prediction']) for r in rows], dtype=np.int64)
    mask = saved != 2
    if len(rows) and not np.array_equal(predictions(p, 0., mask), saved):
        raise ValueError('Saved known decision disagrees with probability class order')
    reports = {}
    for name, ix in groups.items():
        indices = np.asarray(ix, dtype=np.int64)
        m = metrics(p[indices], truth[indices], 0., mask[indices])
        # Zero is recorded as missing evidence; it is never a passing test.
        denominators = {k: m[k] for k in ('known', 'selectedKnown', 'positivePredictions', 'unknown')}
        reports[name] = {
            'samples': len(ix), 'groups': len({rows[i]['componentId'] for i in ix}),
            'sampleIds': [rows[i]['sampleId'] for i in ix], 'metrics': m,
            'denominators': denominators,
            'denominatorsBelow50': {k: n for k, n in denominators.items() if n < 50},
            'evidenceStatus': 'missing_condition_labels' if not ix else
                'denominators_below_50' if any(n < 50 for n in denominators.values()) else 'development_only',
            'independentFinalTest': False,
        }
    return {'requiredConditions': list(ALIASES), 'conditionReports': reports,
            'missingConditions': [name for name in ALIASES if not groups[name]],
            'unclassifiedSampleIds': unclassified, 'unmappedTags': dict(sorted(unmapped.items())),
            'labelCoverage': {'total': len(rows), 'withAtLeastOneRequiredCondition': len(rows)-len(unclassified)},
            'note': 'Overlapping conditions are not independent samples. Union counts each image once. Unmapped/absent tags need pixel review, not automatic normal labels.',
            'operationalReady': False}


def validate_predictions(source, labels):
    """Do not report favorable subsets or silently join a different data version."""
    lookup = {r['sampleId']: r for r in labels}
    if len(lookup) != len(labels):
        raise ValueError('Duplicate reviewed label')
    if not source or not labels:
        raise ValueError('Empty prediction or reviewed label set')
    for variant in {r['variant'] for r in source}:
        rows = [r for r in source if r['variant'] == variant]
        ids = [r['sampleId'] for r in rows]
        if len(set(ids)) != len(ids):
            raise ValueError('Duplicate saved prediction')
        if set(ids) != set(lookup):
            raise ValueError('Saved prediction/review sample sets differ')
        for row in rows:
            label = lookup[row['sampleId']]
            if (row['split'] not in ('train', 'model-selection', 'calibration')
                    or label.get('split') != row['split']
                    or not label.get('componentId')
                    or label['componentId'] != row.get('componentId')
                    or label['study_visual_support'] != row['truth']):
                raise ValueError('Saved prediction/review identity mismatch')
    return lookup


def run(training, labels_path, out):
    out.mkdir(parents=True, exist_ok=False)
    files = [training/'predictions.json', training/'result.json', labels_path,
             Path(__file__), Path(__file__).with_name('train.py')]
    frozen = {str(p): sha(p) for p in files}
    source = read(training/'predictions.json')['rows']
    labels = read(labels_path)['samples']
    lookup = validate_predictions(source, labels)
    write(out/'before.json', {'sources': frozen, 'conditionAliases': {k: sorted(v) for k,v in ALIASES.items()},
          'classification': 'Explicit review tags and visibility only; no model-label inference', 'retuningAllowed': False})
    reports = {}
    for variant in sorted({r['variant'] for r in source}):
        reports[variant] = {}
        variant_rows = [r for r in source if r['variant'] == variant]
        for split in ('train', 'model-selection', 'calibration'):
            rows = []
            for r in variant_rows:
                if r['split'] != split:
                    continue
                label = lookup[r['sampleId']]
                rows.append({**r, 'probabilities': r['calibratedProbabilities'], 'review': label})
            reports[variant][split] = summarize(rows)
    verify_unchanged(frozen)
    write(out/'result.json', {'completedAtUtc': datetime.now(timezone.utc).isoformat(), 'reports': reports,
          'sourcePredictionsUnchanged': True, 'operationalReady': False, 'independentFinalTest': False})
    print({'output': str(out), 'variants': list(reports),
           'missingSelectionConditions': {k:v['model-selection']['missingConditions'] for k,v in reports.items()}})


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--training', type=Path, required=True)
    parser.add_argument('--labels', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    run(args.training, args.labels, args.out)
