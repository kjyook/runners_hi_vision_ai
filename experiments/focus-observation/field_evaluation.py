"""Reserved, immutable field-cohort evaluation with explicit fixture execution.

Original synthetic evaluators and all trained models remain read-only. A
reservation and one atomic claim precede feature extraction, including model A.
This runner records declared provenance, not authenticated human identity.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
from pathlib import Path
import json
import sqlite3
import time
import uuid

import numpy as np
import torch

import field_review as review
import features
import encoder_features as encoder
import dino_spatial as spatial
from calibration import apply_factorized
from conditions import summarize, PARTIAL
from evaluate import load_head
from evaluate_composite import four_way_decision
from train import CLASSES, legacy_encoding, metrics, predictions, probability, development_eligibility

KIND = 'reserved-field-composite-evaluation-v1'
BRANCHES = ('tinyB', 'tinyFusion', 'spatialB', 'spatialFusion')
ALIASES = {'file': 'file-sha', 'board': 'file-sha', 'rgb': 'rgb-sha',
           'sample': 'sample', 'group': 'group', 'family': 'group'}


def lineage(rows):
    if not rows or len({r['sampleId'] for r in rows}) != len(rows):
        raise ValueError('Nonempty unique photo cohort required')
    result = set()
    for row in rows:
        for key in ('sampleId', 'sha256', 'subjectGroup', 'sceneGroup', 'sourceGroup'):
            review.required_text(row.get(key), key)
        result.update((ALIASES.get(ns, ns), value) for ns, value in review.tokens(row))
    return sorted(result)


def reserve(ledger, rows, candidate_sha, manifest_sha, *, mode, diagnostic=False):
    if mode not in ('field', 'fixture'):
        raise ValueError('Explicit field/fixture mode required')
    if type(diagnostic) is not bool or any(not isinstance(v, str) or len(v) != 64
            or any(c not in '0123456789abcdef' for c in v) for v in (candidate_sha, manifest_sha)):
        raise ValueError('Explicit diagnostic boolean and SHA256 identities required')
    ledger = Path(ledger)
    if not ledger.is_file():
        raise ValueError('Existing exposure ledger required')
    tokens = lineage(rows); event_id = uuid.uuid4().hex
    provenance = {'kind': KIND, 'mode': mode, 'candidateSha256': candidate_sha,
                  'manifestSha256': manifest_sha, 'explicitDiagnostic': diagnostic,
                  'sampleCount': len(rows), 'consumedEvenOnFailure': True}
    with sqlite3.connect(ledger, timeout=10, isolation_level=None) as db:
        db.execute('PRAGMA synchronous=FULL'); db.execute('BEGIN IMMEDIATE')
        try:
            previous = set()
            for ns, value in tokens:
                previous.update(r[0] for r in db.execute('SELECT event_id FROM identities WHERE namespace=? AND value=?', (ns, value)))
            if previous and not diagnostic:
                raise ValueError('Previously exposed photo or student/scene/source lineage; diagnostic only')
            provenance.update(previousEventIds=sorted(previous), previousEventCount=len(previous))
            db.execute('INSERT INTO events VALUES (?,?,?,?)', (event_id, review.utc_now(),
                int(diagnostic or mode == 'fixture'), json.dumps(provenance, ensure_ascii=False, allow_nan=False)))
            db.executemany('INSERT INTO identities VALUES (?,?,?)', [(ns, value, event_id) for ns, value in tokens])
            db.execute('COMMIT')
        except BaseException:
            db.execute('ROLLBACK'); raise
    return {'eventId': event_id, 'ledger': str(ledger.resolve()), **provenance,
            'previousEventIds': sorted(previous), 'previousEventCount': len(previous),
            'recordedBeforeInference': True, 'firstUseFieldEvaluation': mode == 'field' and not diagnostic}


def claim(reservation, rows, candidate_sha, manifest_sha):
    event_id = reservation.get('eventId')
    if (not isinstance(event_id, str) or len(event_id) != 32
            or any(c not in '0123456789abcdef' for c in event_id)
            or reservation.get('candidateSha256') != candidate_sha
            or reservation.get('manifestSha256') != manifest_sha
            or reservation.get('recordedBeforeInference') is not True
            or reservation.get('sampleCount') != len(rows)):
        raise ValueError('Reservation identity changed')
    tokens = set(lineage(rows)); ledger = Path(reservation['ledger'])
    if not ledger.is_file():
        raise ValueError('Reservation ledger is missing')
    with sqlite3.connect(ledger, timeout=10, isolation_level=None) as db:
        db.execute('PRAGMA synchronous=FULL'); db.execute('BEGIN IMMEDIATE')
        try:
            event = db.execute('SELECT timestamp_utc,diagnostic,provenance FROM events WHERE event_id=?', (event_id,)).fetchone()
            if not event:
                raise ValueError('Reservation does not exist')
            p = json.loads(event[2])
            expected = {k: reservation[k] for k in ('kind', 'mode', 'candidateSha256', 'manifestSha256', 'explicitDiagnostic', 'sampleCount', 'consumedEvenOnFailure', 'previousEventIds', 'previousEventCount')}
            if p != expected or event[1] != int(p['explicitDiagnostic'] or p['mode'] == 'fixture'):
                raise ValueError('Authoritative reservation provenance differs')
            registered = set(db.execute('SELECT namespace,value FROM identities WHERE event_id=?', (event_id,)))
            if registered != tokens:
                raise ValueError('Reservation does not cover exactly the frozen cohort lineage')
            others = set()
            for ns, value in tokens:
                others.update(r[0] for r in db.execute('SELECT event_id FROM identities WHERE namespace=? AND value=? AND event_id<>?', (ns, value, event_id)))
            if others != set(reservation['previousEventIds']):
                raise ValueError('Another exposure occurred after reservation')
            if others and not p['explicitDiagnostic']:
                raise ValueError('First-use reservation has prior exposures')
            db.execute('CREATE TABLE IF NOT EXISTS field_claims (event_id TEXT PRIMARY KEY, claimed_at_utc TEXT NOT NULL)')
            claimed = review.utc_now()
            try:
                db.execute('INSERT INTO field_claims VALUES (?,?)', (event_id, claimed))
            except sqlite3.IntegrityError as error:
                raise ValueError('Reservation already consumed, including any failed execution') from error
            db.execute('COMMIT')
        except BaseException:
            db.execute('ROLLBACK'); raise
    return {'eventId': event_id, 'reservedAtUtc': event[0], 'claimedBeforeAnyInferenceAtUtc': claimed,
            'consumedEvenOnFailure': True, 'allLineageIdentities': len(tokens)}


def load_manifest(path, *, fixture=False):
    path = Path(path); manifest = review.read(path)
    mode = 'fixture' if fixture else 'field'
    if (manifest.get('schema') != review.KIND or manifest.get('status') != 'labels-frozen'
            or manifest.get('mode') != mode or manifest.get('excludedPhotos') != 0):
        raise ValueError('A complete frozen manifest with explicit field/fixture mode is required')
    encoder.verify(manifest['sources']); encoder.verify(manifest['reviewSources'])
    packet_path = Path(manifest['packetPath']); packet = review.read(packet_path)
    proof = review.read(packet_path.parent/'packet-integrity.json')
    if encoder.sha(packet_path) != proof['packetSha256'] or packet['packetId'] != manifest['packetId']:
        raise ValueError('Packet integrity changed')
    for p, expected in packet['reviewFiles'].items():
        if encoder.sha(packet_path.parent/p) != expected:
            raise ValueError('Blind review artifacts changed')
    rows = manifest['samples']; originals = {r['reviewId']: r for r in packet['samples']}
    if len(rows) != packet['plannedImages'] or manifest['plannedImages'] != len(rows) or {r['reviewId'] for r in rows} != set(originals):
        raise ValueError('Evaluation cannot drop or duplicate planned photos')
    primary, adjudicator = [], None
    for name in manifest['reviewSources']:
        doc = review.read(name)
        if 'reviewer' in doc:
            labels = review.validate_review(doc, packet)
            if name == manifest['adjudication']:
                adjudicator = (doc, labels)
            else:
                primary.append((doc, labels))
    if not primary or len({d['reviewer']['id'] for d, _ in primary}) != len(primary):
        raise ValueError('Missing or duplicated primary review')
    if adjudicator and adjudicator[0]['reviewer']['id'] in {d['reviewer']['id'] for d, _ in primary}:
        raise ValueError('Adjudicator is not separate from primary reviewers')
    conflicts = 0
    for row in rows:
        rid = row['reviewId']; original = originals[rid]
        if any(row.get(k) != value for k, value in original.items()):
            raise ValueError('Image provenance changed after blind review')
        disagreement = len({review.label_signature(labels[rid]) for _, labels in primary}) > 1
        if disagreement and adjudicator is None:
            raise ValueError('Unresolved review disagreement')
        chosen = adjudicator[1][rid] if disagreement else primary[0][1][rid]
        if review.label_signature(row) != review.label_signature(chosen) or row['reason'] != chosen['reason']:
            raise ValueError('Frozen labels differ from independent review records')
        conflicts += int(disagreement)
        if (row['split'] != ('fixture' if fixture else 'sealed-test')
                or row['sourceKind'] != ('fixture' if fixture else 'actual-target-camera')
                or row['humanReviewed'] is not (not fixture)
                or row['exposure']['eligibleForIndependentFinalTest'] is not (not fixture)):
            raise ValueError('Fixture cannot masquerade as human field evidence')
    if conflicts != manifest['conflictCount']:
        raise ValueError('Conflict count changed')
    lineage(rows)
    candidate_path = Path(manifest['candidatePath'])
    if encoder.sha(candidate_path) != manifest['candidateSha256']:
        raise ValueError('Candidate changed after cohort preparation')
    candidate = review.read(candidate_path)
    encoder.verify(candidate['sources']); encoder.verify(candidate['protectedASources'])
    if (set(candidate['models']) != set(BRANCHES) or candidate['classes'] != list(CLASSES)
            or candidate['decisionRule'] != 'All four fixed final gated classes must be the same known class; otherwise unknown.'
            or candidate['reportedProbabilitySource'] != 'Original calibrated Tiny fusion probability; no new averaging/calibration. Null score when final unknown.'):
        raise ValueError('Unsupported frozen composite contract')
    if candidate['pipelines']['tiny'] != encoder.tiny_pipeline():
        raise ValueError('Unsupported Tiny pipeline')
    versions = candidate['pipelines']['dinoSpatial']['runtimeVersions']
    if candidate['pipelines']['dinoSpatial'] != spatial.pipeline(versions):
        raise ValueError('Unsupported spatial pipeline')
    for meta in candidate['models'].values():
        encoder.verify({meta['checkpoint']: meta['sha256'], meta['resultPath']: meta['resultSha256']})
    return manifest, packet, candidate


def quality_report(details, rows):
    if (not rows or len(details) != len(rows) or len({r['sampleId'] for r in rows}) != len(rows)
            or any(d['sampleId'] != r['sampleId'] or d['truth'] != r['study_visual_support']
                   or d['prediction'] not in CLASSES for d, r in zip(details, rows))):
        raise ValueError('Prediction rows must match the whole reviewed cohort')
    p = np.asarray([r['calibratedProbabilities'] for r in details])
    raw = np.asarray([r['rawProbabilities'] for r in details])
    for values in (p, raw):
        if (values.shape != (len(rows), 3) or not np.isfinite(values).all()
                or (values < 0).any() or not np.allclose(values.sum(1), 1., atol=1e-5, rtol=0)):
            raise ValueError('Invalid output probabilities')
    y = np.array([CLASSES.index(r['study_visual_support']) for r in rows])
    accepted = np.array([r['prediction'] != 'unknown' for r in details])
    if not np.array_equal(predictions(p, 0., accepted), [CLASSES.index(d['prediction']) for d in details]):
        raise ValueError('Known decisions disagree with their probability source')
    overall = metrics(p, y, 0., accepted); original = metrics(raw, y, 0.)
    conditions = summarize([{**d, 'probabilities': p[i].tolist(), 'review': rows[i]} for i, d in enumerate(details)])
    by_id = {r['sampleId']: i for i, r in enumerate(rows)}
    assessments = {}
    for name, group in conditions['conditionReports'].items():
        ix = np.array([by_id[s] for s in group['sampleIds']], dtype=np.int64)
        m = group['metrics']; raw_m = metrics(raw[ix], y[ix], 0.)
        check = development_eligibility(m, raw_m)
        if name in PARTIAL or name == 'partial_body_union':
            coverage = check['checks']['knownCoverage']; coverage['target'] = .60
            coverage['passed'] = coverage['value'] is not None and coverage['denominator'] > 0 and coverage['value'] >= .60
            coverage['reason'] = 'met' if coverage['passed'] else 'target_not_met_or_undefined'
            check['failedCriteria'] = [k for k, value in check['checks'].items() if not value['passed']]
            check['eligible'] = not check['failedCriteria']
        # A condition with no reviewed known/unknown examples remains unproven;
        # no absent metric is converted to a perfect score.
        assessments[name] = check
    return {'metrics': overall, 'rawProbabilityMetrics': original,
            'overallCriteria': development_eligibility(overall, original),
            'conditions': conditions, 'conditionCriteria': assessments,
            'missingOrInsufficientConditions': [n for n, c in assessments.items()
                if not c['sampleSizeSufficientForFinalAssessment']],
            'failingConditions': [n for n, c in assessments.items() if not c['eligible']],
            'operationalReady': False}


def evaluate_caches(manifest, candidate, tiny_path, spatial_path):
    tiny, space = encoder.load_cache(tiny_path), encoder.load_cache(spatial_path)
    rows = manifest['samples']
    if len(tiny['index']['rows']) != len(rows) or len(space['index']['rows']) != len(rows):
        raise ValueError('Feature cohort is incomplete')
    for cache, key, dim in ((tiny, 'tiny', 1024), (space, 'dinoSpatial', 13824)):
        if cache['index']['featurePipeline'] != candidate['pipelines'][key] or cache['features'].shape != (len(rows), dim):
            raise ValueError('Frozen feature contract mismatch')
    for row, t, s in zip(rows, tiny['index']['rows'], space['index']['rows']):
        if any(row[k] != t[k] or row[k] != s[k] for k in ('sampleId', 'sha256', 'path', 'groupId')):
            raise ValueError('Feature and reviewed image identity/order differ')
        if any(t[k] != s[k] for k in ('aPredictions', 'fullInputSha256', 'roiInputSha256')):
            raise ValueError('Original A observations differ between branches')
    if not np.array_equal(tiny['logits'], space['logits']):
        raise ValueError('Original A logits differ')
    models = {k: load_head(candidate['models'][k]['checkpoint']) for k in BRANCHES}
    a = legacy_encoding(tiny['index']['rows'])
    with torch.inference_mode():
        tb = models['tinyB'](torch.from_numpy(tiny['features'].copy()))
        sb = models['spatialB'](torch.from_numpy(space['features'].copy()))
        values = {'tinyB': tb, 'spatialB': sb,
            'tinyFusion': models['tinyFusion'](torch.cat((torch.softmax(tb, 1), a), 1)),
            'spatialFusion': models['spatialFusion'](torch.cat((torch.softmax(sb, 1), a), 1))}
    probabilities, decisions = {}, {}
    for name in BRANCHES:
        meta = candidate['models'][name]; raw = probability(values[name]); p = apply_factorized(raw, meta['calibration'])
        probabilities[name] = (raw, p); decisions[name] = predictions(p, meta['threshold'])
    final = four_way_decision([decisions[k] for k in BRANCHES]); raw, p = probabilities['tinyFusion']
    if not np.array_equal(predictions(p, 0., final != 2), final):
        raise ValueError('Final known decisions differ from score source')
    output = [{'sampleId': r['sampleId'], 'componentId': r['componentId'], 'truth': r['study_visual_support'],
        'prediction': CLASSES[final[i]], 'rawProbabilities': raw[i].tolist(), 'calibratedProbabilities': p[i].tolist(),
        'q': None if final[i] == 2 else float(p[i, 1]/p[i, :2].sum()),
        'aPredictions': tiny['index']['rows'][i]['aPredictions'],
        'branches': {k: {'prediction': CLASSES[decisions[k][i]], 'rawProbabilities': probabilities[k][0][i].tolist(),
                        'calibratedProbabilities': probabilities[k][1][i].tolist()} for k in BRANCHES}}
        for i, r in enumerate(rows)]
    return output, quality_report(output, rows)


def run(args):
    started = time.monotonic()
    manifest, packet, candidate = load_manifest(args.manifest, fixture=args.fixture)
    out = Path(args.out).resolve()
    if out == encoder.BASE or not out.is_relative_to(encoder.BASE/'evaluation'):
        raise ValueError('Use a new output directory under the local evaluation directory')
    out.mkdir(parents=True, exist_ok=False)
    reservation = reserve(manifest['ledger'], manifest['samples'], manifest['candidateSha256'], encoder.sha(args.manifest),
                          mode=manifest['mode'], diagnostic=args.diagnostic)
    encoder.write(out/'reservation.json', reservation)
    consumed = claim(reservation, manifest['samples'], manifest['candidateSha256'], encoder.sha(args.manifest))
    encoder.write(out/'claim.json', consumed)
    event = reservation['eventId']; tiny_path = encoder.OUTPUT_ROOT/f'field-{event}-tiny'; spatial_path = encoder.OUTPUT_ROOT/f'field-{event}-spatial'
    frozen = encoder._merge_sources(manifest['sources'], {str(Path(args.manifest).resolve()): encoder.sha(args.manifest),
        str(Path(__file__).resolve()): encoder.sha(__file__)})
    encoder.write(out/'before-inference.json', {'sources': frozen, 'reservation': reservation, 'claim': consumed,
        'candidateId': candidate['candidateId'], 'featureCaches': {'tiny': str(tiny_path), 'spatial': str(spatial_path)},
        'fitting': False, 'retuningAllowed': False, 'postTestWinnerSelection': False})
    try:
        # Derived model inputs omit the human answers. Feature-cache eligibility
        # is false; only the original frozen field manifest defines evaluation.
        inputs = {'samples': [{k: r[k] for k in ('sampleId', 'path', 'sha256', 'groupId')} |
                   {'split': 'field-feature-extraction', 'exposure': {'eligibleForIndependentFinalTest': False}}
                   for r in manifest['samples']], 'reservation': reservation,
                  'purpose': 'Model inputs only; source labels and eligibility are in frozen review manifest.'}
        encoder.write(out/'model-inputs.json', inputs)
        features.run(out/'a-features', [out/'model-inputs.json'], batch_size=1, parity_count=len(manifest['samples']))
        encoder.extract_cache(out/'a-features', tiny_path)
        spatial.run(tiny_path, spatial_path)
        load_manifest(args.manifest, fixture=args.fixture)  # pins checked again after extraction
        details, report = evaluate_caches(manifest, candidate, tiny_path, spatial_path)
        encoder.verify(frozen); encoder.verify(candidate['protectedASources'])
        a_summary = encoder.read(out/'a-features/summary.json')
        encoder.write(out/'predictions.json', {'classes': CLASSES, 'rows': details})
        result = {'completedAtUtc': review.utc_now(), 'kind': KIND, 'candidateId': candidate['candidateId'],
            'mode': manifest['mode'], 'explicitDiagnostic': args.diagnostic, 'exposure': reservation, 'claim': consumed,
            **report, 'firstUseFieldEvaluation': reservation['firstUseFieldEvaluation'],
            'humanReviewDeclared': manifest['mode'] == 'field', 'reviewerIdentityAuthenticated': False,
            'sourceOriginIndependentlyVerified': False, 'independentHumanEvaluation': False,
            'qualityEvidenceScope': 'fixture execution only' if args.fixture else 'declared field cohort; provenance requires external verification',
            'aNativeOnnxParity': a_summary, 'sourcesUnchanged': True, 'device': 'cpu',
            'torchThreads': torch.get_num_threads(), 'seconds': time.monotonic()-started,
            'nextStep': 'Actual source and independent label evidence, adequate denominators, all quality criteria and Chrome validation remain prerequisites.'}
        encoder.write(out/'result.json', result)
        print({'output': str(out), 'mode': manifest['mode'], 'photos': len(details), 'seconds': result['seconds'],
               'qualityEvidenceScope': result['qualityEvidenceScope'], 'operationalReady': False})
    except BaseException as error:
        encoder.write(out/'failure.json', {'errorType': type(error).__name__, 'error': str(error),
            'reservationStillConsumed': True, 'eventId': event, 'operationalReady': False})
        raise


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--manifest', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--fixture', action='store_true')
    parser.add_argument('--diagnostic', action='store_true')
    args = parser.parse_args()
    torch.set_num_threads(1); torch.set_num_interop_threads(1)
    run(args)
