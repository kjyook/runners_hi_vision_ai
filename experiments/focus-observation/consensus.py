"""Development-only A/B agreement deferral over frozen calibrated B predictions.

A remains unchanged. A's observation mapping can only defer B, never create a
known label or a probability. All known-truth rows remain in Brier/ECE scoring.
This alternative was proposed after development error review, not preregistered
as an independent final-test policy; it requires new independent validation.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
from pathlib import Path

import numpy as np

from features import read, sha, verify_unchanged, write
from train import (AXES, CLASSES, choose_threshold, development_eligibility,
                   metrics, predictions)


def acceptance_mask(probabilities, rows):
    p = np.asarray(probabilities, dtype=np.float64)
    if (p.shape != (len(rows), 3) or not np.isfinite(p).all() or (p < 0).any()
            or not np.allclose(p.sum(1), 1., atol=1e-5, rtol=0)):
        raise ValueError("Expected finite three-class probabilities")
    a_labels = []
    for row in rows:
        a = row['aPredictions']
        if set(a) != set(AXES) or any(v not in CLASSES for v in a.values()):
            raise ValueError("Expected unchanged A five-axis observations")
        label = 2
        if a['person_visible'] == 'yes':
            if a['desk_resting'] == 'yes':
                label = 0
            elif a['reading_or_writing'] == 'yes' and a['phone_interaction'] == 'no':
                label = 1
        a_labels.append(label)
    a_labels = np.asarray(a_labels)
    return (a_labels != 2) & (a_labels == p.argmax(1))


def run(training, out):
    out.mkdir(parents=True, exist_ok=False)
    frozen = {str(p): sha(p) for p in (training/'result.json', training/'predictions.json',
              training/'pre-fit.json', Path(__file__), Path(__file__).with_name('train.py'))}
    result, saved = read(training/'result.json'), read(training/'predictions.json')
    rows = [r for r in saved['rows'] if r['variant'] == 'b']
    if len(rows) != len({r['sampleId'] for r in rows}):
        raise ValueError('Duplicate B prediction rows')
    if {r['split'] for r in rows} != {'train', 'model-selection', 'calibration'}:
        raise ValueError('Consensus experiment accepts development splits only')
    write(out/'before.json', {'sources': frozen, 'policy': 'a-b-agreement-deferral-v1',
          'proposedAfterDevelopmentInspection': True, 'calibrationFitSplit': 'calibration',
          'independentFinalTest': False, 'candidate': 'frozen B plus A agreement; existing learned fusion excluded',
          'probabilityPolicy': 'B calibrated probabilities unchanged; disagreement only suppresses the returned label',
          'thresholdPolicy': 'same accuracy/precision/unknown constraints, maximize coverage on calibration only'})
    raw = np.asarray([r['rawProbabilities'] for r in rows])
    p = np.asarray([r['calibratedProbabilities'] for r in rows])
    truth = np.array([CLASSES.index(r['truth']) for r in rows])
    mask, raw_mask = acceptance_mask(p, rows), acceptance_mask(raw, rows)
    split = {s: np.array([i for i, r in enumerate(rows) if r['split'] == s])
             for s in ('train', 'model-selection', 'calibration')}
    cal = split['calibration']
    threshold, gate = choose_threshold(p[cal], truth[cal], mask[cal])
    raw_threshold, _ = choose_threshold(raw[cal], truth[cal], raw_mask[cal])
    measured = {s: {'calibrated': metrics(p[ix], truth[ix], threshold, mask[ix]),
                    'raw': metrics(raw[ix], truth[ix], raw_threshold, raw_mask[ix])}
                for s, ix in split.items()}
    eligibility = development_eligibility(measured['model-selection']['calibrated'],
                                          measured['model-selection']['raw'])
    pred = predictions(p, threshold, mask)
    detail = [{**r, 'variant': 'a+b-consensus', 'prediction': CLASSES[pred[i]],
               'agreementEligible': bool(mask[i]),
               'q': None if pred[i] == 2 else float(p[i, 1]/p[i, :2].sum())}
              for i, r in enumerate(rows)]
    verify_unchanged(frozen)
    report = {'completedAtUtc': datetime.now(timezone.utc).isoformat(),
              'sourceTraining': str(training), 'sourceBCheckpointSha256': result['variants']['b']['checkpointSha256'],
              'policy': 'a-b-agreement-deferral-v1', 'threshold': threshold, 'rawThreshold': raw_threshold,
              'calibration': result['variants']['b']['calibration'], 'gate': gate,
              'splitMetrics': measured, 'developmentEligibility': eligibility,
              'frozenInputsUnchanged': True, 'originalAAndBCopiedUnchanged': True,
              'operationalReady': False, 'independentFinalTest': False,
              'limitations': ['Adaptive development policy, not an independent test result.',
                             'A errors can cause unnecessary deferrals or shared wrong labels.',
                             'Probability diagnostics describe B; agreement is not an additional calibration.',
                             'Body-condition minimum counts and actual-use independent review still required.',
                             'No ONNX/browser integration of this decision policy in this experiment.']}
    write(out/'predictions.json', {'classes': list(CLASSES), 'rows': detail})
    write(out/'result.json', report)
    print({'output': str(out), 'eligible': eligibility['eligible'],
           'failedCriteria': eligibility['failedCriteria']})


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--training', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    run(args.training, args.out)
