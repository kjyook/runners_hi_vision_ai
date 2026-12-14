"""Evaluate a pre-frozen four-head candidate without fitting or test reuse.

An exposure reservation must precede feature extraction. A separate exclusive
claim consumes that reservation before classifier inference, including failed
runs. Explicit diagnostic reruns never become a new first-use test.
"""
from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import sqlite3

import numpy as np
import torch

from calibration import apply_factorized
from conditions import summarize
from encoder_features import load_cache
from evaluate import assert_unseen, load_head
from exposure import identities, record_exposure
from features import BASE, read, sha, verify_unchanged, write
from train import CLASSES, legacy_encoding, metrics, predictions, probability, development_eligibility


def claim_reservation(reservation, rows, candidate_sha, manifest_sha, claims_dir):
    """Validate authoritative ledger identities and consume exactly once."""
    ledger = Path(reservation['ledger'])
    if (not ledger.is_file() or reservation.get('diagnostic') is not False
            or reservation.get('recordedBeforeInference') is not True
            or reservation.get('previousEventCount') != 0
            or reservation.get('sampleCount') != len(rows)):
        raise ValueError('Expected first-use reservation recorded before extraction')
    event_id = reservation['eventId']
    if not isinstance(event_id, str) or len(event_id) != 32 or any(c not in '0123456789abcdef' for c in event_id):
        raise ValueError('Invalid exposure event identity')
    import json
    with sqlite3.connect(ledger) as connection:
        event = connection.execute('SELECT timestamp_utc,diagnostic,provenance FROM events WHERE event_id=?',
                                   (event_id,)).fetchone()
        if not event or event[1] != 0:
            raise ValueError('First-use event missing from ledger')
        provenance = json.loads(event[2])
        if (provenance.get('candidateSha256') != candidate_sha
                or provenance.get('manifestSha256') != manifest_sha):
            raise ValueError('Reservation belongs to another candidate or manifest')
        registered = set(connection.execute('SELECT namespace,value FROM identities WHERE event_id=?', (event_id,)))
        wanted = set(identities(rows))
        if registered != wanted:
            raise ValueError('Reservation identities differ from evaluation photos')
        for namespace, value in wanted:
            others = {r[0] for r in connection.execute(
                'SELECT event_id FROM identities WHERE namespace=? AND value=?', (namespace, value))}
            if others != {event_id}:
                raise ValueError('Evaluation photos have another exposure event')
    claims_dir = Path(claims_dir)
    claims_dir.mkdir(parents=True, exist_ok=True)
    path = claims_dir/f'{event_id}.json'
    value = {'eventId': event_id, 'candidateSha256': candidate_sha, 'manifestSha256': manifest_sha,
             'claimedBeforeClassifierInferenceAtUtc': datetime.now(timezone.utc).isoformat(),
             'reservationAtUtc': event[0], 'rows': len(rows), 'consumedEvenOnFailure': True}
    try:
        write(path, value)
    except FileExistsError as error:
        raise ValueError('Reservation already consumed; only an explicit diagnostic rerun is allowed') from error
    return {**value, 'claimPath': str(path.resolve())}


def four_way_decision(parts):
    if len(parts) != 4:
        raise ValueError('Exactly four final branch decisions are required')
    arrays = [np.asarray(p) for p in parts]
    if any(p.ndim != 1 or p.shape != arrays[0].shape or not np.isin(p, [0, 1, 2]).all() for p in arrays):
        raise ValueError('Invalid branch shape or class')
    accepted = arrays[0] != 2
    for p in arrays[1:]:
        accepted &= p == arrays[0]
    return np.where(accepted, arrays[0], 2)


def assert_planned_cohort(plan, rows):
    expected = {job['groupId']: job['plannedCells'] for job in plan['jobs']}
    actual = Counter(row['groupId'] for row in rows)
    if (len(expected) != len(plan['jobs']) or len(rows) != plan['plannedImages']
            or sum(expected.values()) != plan['plannedImages'] or dict(actual) != expected):
        raise ValueError('Evaluation must include every planned board and photo')


def run(args):
    args.out.mkdir(parents=True, exist_ok=False)
    plan, manifest, candidate = read(args.plan), read(args.manifest), read(args.candidate)
    verify_unchanged(plan['sources'])
    verify_unchanged(manifest['sources'])
    if str(args.candidate.resolve()) != plan['candidatePath'] or sha(args.candidate) != plan['candidateSha256']:
        raise ValueError('Candidate differs from the pre-generation plan')
    verify_unchanged(candidate['sources'])
    verify_unchanged(candidate['protectedASources'])
    development = read(args.development)['samples']
    if plan['sources'].get(str(args.development.resolve())) != sha(args.development):
        raise ValueError('Development inventory is not pinned by the plan')
    samples = manifest['samples']
    assert_planned_cohort(plan, samples)
    assert_unseen(development, samples, diagnostic=args.diagnostic)
    for key in ('sampleId', 'sha256', 'decodedRgbSha256'):
        if len({r[key] for r in samples}) != len(samples):
            raise ValueError(f'Duplicate evaluation {key}')
        if {r[key] for r in samples} & {r.get(key) for r in development}:
            raise ValueError(f'Evaluation/development {key} overlap')
    if any(r.get('split') != 'sealed-test' or r.get('study_visual_support') not in CLASSES
           or not r.get('reason') or r.get('humanReviewed') is not False for r in samples):
        raise ValueError('Expected literal reviewed synthetic sealed-test labels')
    tiny, spatial = load_cache(args.tiny_cache), load_cache(args.spatial_cache)
    for cache, key, dimension in ((tiny, 'tiny', 1024), (spatial, 'dinoSpatial', 13824)):
        if (cache['index'].get('featurePipeline') != candidate['pipelines'][key]
                or cache['features'].shape != (len(samples), dimension)):
            raise ValueError('Evaluation feature pipeline or dimensions mismatch')
    lookup = {r['sampleId']: r for r in samples}
    rows = []
    for a, s in zip(tiny['index']['rows'], spatial['index']['rows']):
        if any(a.get(k) != s.get(k) for k in ('sampleId', 'sha256', 'aPredictions', 'fullInputSha256', 'roiInputSha256')):
            raise ValueError('Two feature paths have different sample identity or A outputs')
        source = lookup[a['sampleId']]
        if source['sha256'] != a['sha256'] or source['groupId'] != a['groupId']:
            raise ValueError('Review and feature identity mismatch')
        rows.append({**a, 'componentId': source['componentId'], 'split': 'sealed-test', 'review': source})
    if {r['sampleId'] for r in rows} != set(lookup) or not np.array_equal(tiny['logits'], spatial['logits']):
        raise ValueError('Missing/duplicate photos or changed A logits')
    frozen = {str(p.resolve()): sha(p) for p in (args.plan, args.manifest, args.candidate, args.reservation,
              args.development, args.tiny_cache/'index.json', args.spatial_cache/'index.json', Path(__file__))}
    models = {}
    for key, meta in candidate['models'].items():
        if sha(meta['checkpoint']) != meta['sha256'] or sha(meta['resultPath']) != meta['resultSha256']:
            raise ValueError('Frozen model changed')
        frozen[str(Path(meta['checkpoint']).resolve())] = meta['sha256']
        frozen[str(Path(meta['resultPath']).resolve())] = meta['resultSha256']
        models[key] = load_head(meta['checkpoint'])
    if args.diagnostic:
        event = record_exposure(BASE/'evaluation/exposure.sqlite3', samples, diagnostic=True,
            provenance={'purpose': 'Explicit composite diagnostic rerun', 'candidateSha256': sha(args.candidate),
                        'manifestSha256': sha(args.manifest)})
    else:
        event = claim_reservation(read(args.reservation), samples, sha(args.candidate), sha(args.manifest),
                                  BASE/'evaluation/exposure-claims')
    write(args.out/'before-inference.json', {'sources': frozen, 'exposure': event,
        'fitting': False, 'retuningAllowed': False, 'postTestWinnerSelection': False,
        'diagnostic': args.diagnostic, 'candidateId': candidate['candidateId']})
    x = torch.from_numpy(tiny['features']); sx = torch.from_numpy(spatial['features']); a = legacy_encoding(rows)
    with torch.inference_mode():
        tb, sb = models['tinyB'](x), models['spatialB'](sx)
        logits = {'tinyB': tb, 'spatialB': sb,
                  'tinyFusion': models['tinyFusion'](torch.cat((torch.softmax(tb, 1), a), 1)),
                  'spatialFusion': models['spatialFusion'](torch.cat((torch.softmax(sb, 1), a), 1))}
    values, decisions = {}, {}
    for key, value in logits.items():
        meta = candidate['models'][key]
        raw = probability(value); calibrated = apply_factorized(raw, meta['calibration'])
        values[key] = (raw, calibrated)
        decisions[key] = predictions(calibrated, meta['threshold'])
    final = four_way_decision([decisions[k] for k in ('tinyB', 'tinyFusion', 'spatialB', 'spatialFusion')])
    raw, p = values['tinyFusion']; accepted = final != 2
    if not np.array_equal(predictions(p, 0., accepted), final):
        raise ValueError('Final decision inconsistent with score source')
    truth = np.array([CLASSES.index(r['review']['study_visual_support']) for r in rows])
    details = [{'sampleId': r['sampleId'], 'componentId': r['componentId'], 'split': 'sealed-test',
        'truth': CLASSES[truth[i]], 'prediction': CLASSES[final[i]], 'model': candidate['candidateId'],
        'rawProbabilities': raw[i].tolist(), 'calibratedProbabilities': p[i].tolist(),
        'q': None if final[i] == 2 else float(p[i, 1]/p[i, :2].sum()),
        'branches': {k: {'prediction': CLASSES[decisions[k][i]], 'rawProbabilities': values[k][0][i].tolist(),
                        'calibratedProbabilities': values[k][1][i].tolist()} for k in values}}
        for i, r in enumerate(rows)]
    report = metrics(p, truth, 0., accepted); raw_report = metrics(raw, truth, 0.)
    scoped = [{**d, 'probabilities': p[i].tolist(), 'review': rows[i]['review']} for i, d in enumerate(details)]
    group_reports = {}
    for group in sorted({r['componentId'] for r in rows}):
        ix = np.array([i for i, r in enumerate(rows) if r['componentId'] == group])
        group_reports[group] = metrics(p[ix], truth[ix], 0., accepted[ix])
    verify_unchanged(frozen); verify_unchanged(plan['sources']); verify_unchanged(candidate['protectedASources'])
    write(args.out/'predictions.json', {'rows': details, 'classes': CLASSES})
    write(args.out/'result.json', {'completedAtUtc': datetime.now(timezone.utc).isoformat(),
        'candidateId': candidate['candidateId'], 'metrics': report, 'rawProbabilityMetrics': raw_report,
        'engineeringCriteria': development_eligibility(report, raw_report), 'conditions': summarize(scoped),
        'groups': group_reports, 'exposure': event, 'firstUseFrozenSyntheticTest': not args.diagnostic,
        'independentHumanEvaluation': False, 'independentPopulationEvaluation': False, 'operationalReady': False,
        'allFrozenSourcesUnchanged': True, 'limits': plan['limits']})
    print({'candidate': candidate['candidateId'], 'images': len(rows), 'groups': len(group_reports),
           'metrics': report, 'failedCriteria': development_eligibility(report, raw_report)['failedCriteria'],
           'operationalReady': False})


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    for name in ('plan', 'manifest', 'candidate', 'reservation', 'development', 'tiny-cache', 'spatial-cache', 'out'):
        parser.add_argument('--'+name, type=Path, required=True)
    parser.add_argument('--diagnostic', action='store_true')
    args = parser.parse_args()
    torch.set_num_threads(1); torch.set_num_interop_threads(1)
    run(args)
