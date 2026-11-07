"""Local, prediction-blind field-photo intake and independent label collection.

This prepares evidence; it does not authenticate a human, certify a photo's
claimed origin, run a model, or declare operational quality. Unresolved reviews
retain every photo and cannot be silently dropped from an evaluation cohort.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import secrets
import shutil
import sqlite3

from PIL import Image, ImageOps

from dataset import LINEAGE_KEYS, file_sha, rgb_sha, lineage_tokens

KIND = 'focus-blind-field-review-v1'
CLASSES = ('no', 'yes', 'unknown')
VISIBILITY = ('visible', 'occluded', 'out_of_frame', 'unknown')
HEAD = {'yaw': ('left', 'center', 'right', 'unknown'),
        'pitch': ('up', 'level', 'down', 'unknown')}
GAZE = ('front', 'down', 'left', 'right', 'up', 'unknown')
CONDITIONS = ('face_only', 'head_or_eyes_out_of_frame', 'hands_or_materials_only',
              'torso_or_back_only', 'eye_occlusion', 'hands_or_book_out_of_frame',
              'foreground_partial_with_background_person', 'empty_seat',
              'low_light_or_blur', 'ordinary_upper_body')
ATTESTATIONS = ('directPixelReview', 'blindToModelPredictions', 'independentOfModelDevelopment')


def read(path):
    return json.loads(Path(path).read_text())


def write(path, value):
    with Path(path).open('x') as f:
        json.dump(value, f, ensure_ascii=False, indent=2, allow_nan=False)
        f.write('\n')


def required_text(value, name):
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f'Missing {name}')
    return value


def utc_now():
    return datetime.now(timezone.utc).isoformat()


def tokens(row):
    # Same legacy namespaces plus stable field provenance. No face recognition.
    result = lineage_tokens(row)
    for key in ('subjectGroup', 'sceneGroup', 'sourceGroup'):
        if row.get(key):
            result.add(('field-'+key, row[key]))
    if row.get('orientedRgbSha256'):
        result.add(('rgb', row['orientedRgbSha256']))
    if row.get('componentId'):
        result.add(('group', row['componentId']))
    return result


def check_unseen(rows, development, ledger):
    old = set().union(*(tokens(r) for r in development)) if development else set()
    if any(tokens(r) & old for r in rows):
        raise ValueError('Field cohort overlaps development identities or lineage')
    ledger = Path(ledger)
    if not ledger.is_file():
        raise ValueError('Existing exposure ledger is required; absence is not proof of no exposure')
    aliases = {'file': 'file-sha', 'board': 'file-sha', 'rgb': 'rgb-sha', 'sample': 'sample',
               'group': 'group', 'family': 'group'}
    with sqlite3.connect(ledger.resolve().as_uri()+'?mode=ro', uri=True) as db:
        for row in rows:
            for ns, value in tokens(row):
                namespace = aliases.get(ns, ns)
                if db.execute('SELECT 1 FROM identities WHERE namespace=? AND value=? LIMIT 1',
                              (namespace, value)).fetchone():
                    raise ValueError('Field cohort contains previously exposed source or group')


def components(rows):
    parent = list(range(len(rows)))
    def root(i):
        while parent[i] != i:
            parent[i] = parent[parent[i]]; i = parent[i]
        return i
    seen = {}
    for i, row in enumerate(rows):
        for token in tokens(row):
            if token in seen:
                a, b = root(i), root(seen[token]); parent[a] = b
            else:
                seen[token] = i
    groups = {}
    for i, row in enumerate(rows):
        groups.setdefault(root(i), []).append(row)
    for group in groups.values():
        identity = 'field-component-'+hashlib.sha256('\n'.join(sorted(r['sampleId'] for r in group)).encode()).hexdigest()[:20]
        for row in group:
            row['componentId'] = identity


def blank_label(review_id):
    return {'reviewId': review_id, 'study_visual_support': None, 'reason': '',
            'visibility': {p: None for p in ('eyes', 'face', 'hands', 'book')},
            'head': {p: None for p in HEAD}, 'gaze': None, 'partialBodyConditions': []}


def prepare(intake_path, development_path, candidate_path, ledger, out, *, mode='field'):
    if mode not in ('field', 'fixture'):
        raise ValueError('Expected field or fixture mode')
    intake, development, candidate = read(intake_path), read(development_path), read(candidate_path)
    required_text(intake.get('collectionId'), 'collectionId')
    required_text(intake.get('sourceCustodian'), 'sourceCustodian')
    required_text(intake.get('captureContext'), 'captureContext')
    if intake.get('sourceKind') != ('actual-target-camera' if mode == 'field' else 'fixture'):
        raise ValueError('Source kind does not match field/fixture mode')
    required_text(candidate.get('candidateId'), 'candidateId')
    if mode == 'field' and not candidate.get('models'):
        raise ValueError('Field preparation requires a pre-frozen model candidate')
    candidate_sources = {}
    if candidate.get('models'):
        for model in candidate['models'].values():
            for path_key, hash_key in (('checkpoint', 'sha256'), ('resultPath', 'resultSha256')):
                p = Path(required_text(model.get(path_key), path_key))
                if file_sha(p) != model.get(hash_key):
                    raise ValueError('Frozen model artifact changed')
                candidate_sources[str(p.resolve())] = model[hash_key]
    for key in ('sources', 'protectedASources'):
        for p, expected in candidate.get(key, {}).items():
            if file_sha(Path(p)) != expected:
                raise ValueError('Frozen candidate source changed')
            candidate_sources[str(Path(p).resolve())] = expected
    samples = intake.get('samples')
    if not isinstance(samples, list) or not samples:
        raise ValueError('Nonempty, complete intake cohort required')
    rows, ids, files, pixels = [], set(), set(), set()
    for source in samples:
        sid = required_text(source.get('sampleId'), 'sampleId')
        path = Path(required_text(source.get('path'), 'path')).resolve()
        if not path.is_file():
            raise ValueError('Image is missing')
        # Copy only whitelisted provenance; never copy labels/prompts/predictions.
        row = {'sampleId': sid, 'path': str(path), 'sourceKind': intake['sourceKind']}
        for key in ('subjectGroup', 'sceneGroup', 'sourceGroup'):
            row[key] = required_text(source.get(key), key)
        row['groupId'] = row['sourceGroup']
        if source.get('groupId') is not None and source['groupId'] != row['groupId']:
            raise ValueError('Intake groupId must match sourceGroup')
        row['sha256'] = file_sha(path)
        with Image.open(path) as im:
            if im.format not in ('PNG', 'JPEG', 'WEBP') or getattr(im, 'n_frames', 1) != 1:
                raise ValueError('Only single-frame PNG/JPEG/WebP photos are supported')
            oriented = ImageOps.exif_transpose(im)
            if min(oriented.size) < 2:
                raise ValueError('Invalid image dimensions')
            row.update(decodedRgbSha256=rgb_sha(im), orientedRgbSha256=rgb_sha(oriented),
                       size=list(oriented.size), imageFormat=im.format)
        for key in LINEAGE_KEYS:
            if key not in row and source.get(key) is not None:
                row[key] = required_text(source[key], key)
        if sid in ids or row['sha256'] in files or row['orientedRgbSha256'] in pixels:
            raise ValueError('Duplicate sample, file or decoded image in complete cohort')
        ids.add(sid); files.add(row['sha256']); pixels.add(row['orientedRgbSha256']); rows.append(row)
    check_unseen(rows, development['samples'], ledger)
    components(rows)
    out = Path(out); out.mkdir(parents=True, exist_ok=False)
    blind = out/'review'; images = blind/'images'; images.mkdir(parents=True)
    collection_token = secrets.token_hex(16)
    # Random order/opaque IDs provide no model result, source name, or group hint.
    secrets.SystemRandom().shuffle(rows)
    display = []
    for row in rows:
        rid = secrets.token_hex(12)
        ext = {'PNG': '.png', 'JPEG': '.jpg', 'WEBP': '.webp'}[row['imageFormat']]
        relative = 'images/'+rid+ext
        shutil.copyfile(row['path'], blind/relative)
        if file_sha(blind/relative) != row['sha256']:
            raise ValueError('Copied image changed')
        row.update(reviewId=rid, reviewImage=relative)
        display.append({'reviewId': rid, 'image': relative})
    template = {'schema': KIND, 'packetId': collection_token, 'reviewer': {'id': '', 'kind': None},
                'attestations': {k: False for k in ATTESTATIONS}, 'completedAtUtc': None,
                'samples': [blank_label(r['reviewId']) for r in rows]}
    payload = {'packetId': collection_token, 'mode': mode, 'samples': display, 'template': template}
    template_path = Path(__file__).with_name('field_review.html')
    html = template_path.read_text().replace('/*PACKET_JSON*/null', json.dumps(payload, ensure_ascii=False).replace('<', '\\u003c'))
    (blind/'index.html').write_text(html)
    write(blind/'blank-review.json', template)
    sources = {**candidate_sources, **{str(Path(p).resolve()): file_sha(Path(p)) for p in
               (intake_path, development_path, candidate_path, Path(__file__), template_path)}}
    sources.update({r['path']: r['sha256'] for r in rows})
    review_files = {str(p.relative_to(out)): file_sha(p) for p in blind.rglob('*') if p.is_file()}
    packet = {'schema': KIND, 'packetId': collection_token, 'mode': mode,
        'preparedAtUtc': utc_now(), 'candidateId': candidate['candidateId'],
        'candidatePath': str(Path(candidate_path).resolve()), 'candidateSha256': file_sha(Path(candidate_path)),
        'developmentPath': str(Path(development_path).resolve()), 'ledger': str(Path(ledger).resolve()),
        'collectionId': intake['collectionId'], 'sourceCustodian': intake['sourceCustodian'],
        'captureContext': intake['captureContext'], 'sourceOriginVerification': 'custodian-declaration-only',
        'plannedImages': len(rows), 'samples': rows, 'sources': sources, 'reviewFiles': review_files,
        'modelInferencePerformed': False, 'humanReviewReceived': False, 'operationalReady': False,
        'limits': ['Share only review directory, not source manifest or model artifacts.',
                   'Raw image bytes remain unchanged; visible/embedded image metadata may carry contextual cues.',
                   'Origin and reviewer identity require external evidence; this tool records declarations.']}
    write(out/'packet.json', packet)
    write(out/'packet-integrity.json', {'packetSha256': file_sha(out/'packet.json'),
                                      'plannedImages': len(rows), 'packetId': collection_token})
    return packet


def validate_packet(path):
    path = Path(path); packet = read(path)
    proof = read(path.parent/'packet-integrity.json')
    if (proof.get('packetSha256') != file_sha(path)
            or proof.get('packetId') != packet.get('packetId')
            or proof.get('plannedImages') != packet.get('plannedImages')):
        raise ValueError('Packet integrity proof differs from planned cohort')
    if packet.get('schema') != KIND or len(packet['samples']) != packet['plannedImages']:
        raise ValueError('Invalid packet or changed planned cohort')
    for p, expected in packet['sources'].items():
        if file_sha(Path(p)) != expected:
            raise ValueError('Frozen packet source changed')
    for p, expected in packet['reviewFiles'].items():
        if file_sha(path.parent/p) != expected:
            raise ValueError('Blind review artifact changed')
    for row in packet['samples']:
        if file_sha(path.parent/'review'/row['reviewImage']) != row['sha256']:
            raise ValueError('Blind image and original identity differ')
    if file_sha(Path(packet['candidatePath'])) != packet['candidateSha256']:
        raise ValueError('Frozen candidate changed')
    check_unseen(packet['samples'], read(packet['developmentPath'])['samples'], packet['ledger'])
    return packet


def validate_review(review, packet, *, adjudication=False):
    if review.get('schema') != KIND or review.get('packetId') != packet['packetId']:
        raise ValueError('Review belongs to a different packet')
    actor = review.get('reviewer', {})
    required_text(actor.get('id'), 'reviewer ID')
    if actor.get('kind') not in ('human', 'agent'):
        raise ValueError('Reviewer kind must explicitly be human or agent')
    if packet['mode'] == 'field' and actor['kind'] != 'human':
        raise ValueError('Agent labels cannot establish independent human field evidence')
    if (set(review.get('attestations', {})) != set(ATTESTATIONS)
            or any(type(v) is not bool for v in review['attestations'].values())):
        raise ValueError('Explicit boolean review declarations required')
    if packet['mode'] == 'field' and any(review['attestations'][k] is not True for k in ATTESTATIONS):
        raise ValueError('Direct, blind and independent review declarations required')
    completed = review.get('completedAtUtc')
    try:
        when = datetime.fromisoformat(completed.replace('Z', '+00:00'))
        prepared = datetime.fromisoformat(packet['preparedAtUtc'])
        if when.tzinfo is None or when < prepared or when > datetime.now(timezone.utc):
            raise ValueError('Review timestamp is outside the packet lifetime')
    except (AttributeError, TypeError, ValueError) as error:
        raise ValueError('Valid completedAtUtc after packet preparation is required') from error
    samples = review.get('samples', [])
    ids = [r.get('reviewId') for r in samples]
    wanted = {r['reviewId'] for r in packet['samples']}
    if len(ids) != len(set(ids)) or set(ids) != wanted:
        raise ValueError('Review must cover every planned photo exactly once')
    for row in samples:
        if row.get('study_visual_support') not in CLASSES:
            raise ValueError('Unwritten label is not the unknown class')
        required_text(row.get('reason'), 'pixel-based reason')
        visibility = row.get('visibility', {})
        if set(visibility) != {'eyes', 'face', 'hands', 'book'} or any(v not in VISIBILITY for v in visibility.values()):
            raise ValueError('Complete reviewed visibility labels required')
        if set(row.get('head', {})) != set(HEAD) or any(row['head'][k] not in classes for k, classes in HEAD.items()):
            raise ValueError('Complete reviewed head labels required')
        if row.get('gaze') not in GAZE:
            raise ValueError('Reviewed gaze label required')
        if visibility['eyes'] != 'visible' and row['gaze'] != 'unknown':
            raise ValueError('Nonvisible eyes cannot have known gaze')
        if visibility['face'] != 'visible' and any(v != 'unknown' for v in row['head'].values()):
            raise ValueError('Nonvisible face cannot have known head direction')
        tags = row.get('partialBodyConditions')
        if not isinstance(tags, list) or len(tags) != len(set(tags)) or any(t not in CONDITIONS for t in tags):
            raise ValueError('Invalid reviewed camera conditions')
    return {r['reviewId']: r for r in samples}


def label_signature(row):
    return (row['study_visual_support'], tuple(sorted(row['visibility'].items())),
            tuple(sorted(row['head'].items())), row['gaze'], tuple(sorted(row['partialBodyConditions'])))


def finalize(packet_path, review_paths, out, *, adjudication_path=None):
    packet = validate_packet(packet_path)
    if not review_paths:
        raise ValueError('At least one independently written review is required')
    reviews = [read(p) for p in review_paths]
    actors = [r.get('reviewer', {}).get('id') for r in reviews]
    if len(actors) != len(set(actors)):
        raise ValueError('Duplicate reviewer identity is not an independent review')
    labels = [validate_review(r, packet) for r in reviews]
    disagreements = [r['reviewId'] for r in packet['samples']
                     if len({label_signature(l[r['reviewId']]) for l in labels}) != 1]
    adjudicator = None
    if adjudication_path is not None:
        adjudication = read(adjudication_path)
        if adjudication.get('reviewer', {}).get('id') in actors:
            raise ValueError('Adjudicator must have a separate reviewer identity')
        adjudicator = validate_review(adjudication, packet, adjudication=True)
    source_paths = [Path(packet_path), Path(packet_path).parent/'packet-integrity.json', *map(Path, review_paths)]
    if adjudication_path is not None:
        source_paths.append(Path(adjudication_path))
    out = Path(out); out.mkdir(parents=True, exist_ok=False)
    sources = {str(p.resolve()): file_sha(p) for p in source_paths}
    if disagreements and adjudicator is None:
        report = {'schema': KIND, 'packetId': packet['packetId'], 'status': 'needs-adjudication',
                  'conflictingReviewIds': disagreements, 'plannedImages': packet['plannedImages'],
                  'excludedPhotos': 0, 'sources': sources, 'modelInferencePerformed': False, 'operationalReady': False}
        write(out/'review-status.json', report)
        return report
    samples = []
    for original in packet['samples']:
        rid = original['reviewId']
        chosen = adjudicator[rid] if rid in disagreements else labels[0][rid]
        used = [adjudication['reviewer']] if rid in disagreements else [r['reviewer'] for r in reviews]
        samples.append({**original, **{k: chosen[k] for k in
            ('study_visual_support', 'reason', 'visibility', 'head', 'gaze', 'partialBodyConditions')},
            'split': 'sealed-test' if packet['mode'] == 'field' else 'fixture',
            'humanReviewed': packet['mode'] == 'field' and all(a['kind'] == 'human' for a in used), 'reviewers': used,
            'reviewEvidence': 'self-declared identity, direct blind review and model-development independence',
            'adjudicated': rid in disagreements,
            'exposure': {'eligibleForIndependentFinalTest': packet['mode'] == 'field',
                         'reservationRequiredBeforeInference': True}})
    manifest = {'schema': KIND, 'packetId': packet['packetId'], 'status': 'labels-frozen',
        'mode': packet['mode'], 'plannedImages': len(samples), 'samples': samples,
        'candidatePath': packet['candidatePath'], 'candidateSha256': packet['candidateSha256'],
        'packetPath': str(Path(packet_path).resolve()), 'ledger': packet['ledger'],
        'sources': {**packet['sources'], **sources}, 'reviewSources': sources,
        'reviewDeclarations': [{k: r[k] for k in ('reviewer', 'attestations', 'completedAtUtc')} for r in reviews],
        'adjudication': None if adjudication_path is None else str(Path(adjudication_path).resolve()),
        'conflictCount': len(disagreements), 'excludedPhotos': 0, 'modelInferencePerformed': False,
        'reviewerIdentityAuthenticated': False, 'sourceOriginIndependentlyVerified': False,
        'independentHumanEvaluation': False, 'operationalReady': False,
        'nextStep': 'Verify real source/reviewer provenance, then reserve all lineage identities before any model inference; do not use synthetic-only evaluator.'}
    write(out/'manifest.json', manifest)
    return manifest


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest='command', required=True)
    p = sub.add_parser('prepare')
    for name in ('intake', 'development', 'candidate', 'ledger', 'out'):
        p.add_argument('--'+name, type=Path, required=True)
    p.add_argument('--mode', choices=('field', 'fixture'), default='field')
    f = sub.add_parser('finalize')
    f.add_argument('--packet', type=Path, required=True)
    f.add_argument('--reviews', type=Path, nargs='+', required=True)
    f.add_argument('--adjudication', type=Path)
    f.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    if args.command == 'prepare':
        result = prepare(args.intake, args.development, args.candidate, args.ledger, args.out, mode=args.mode)
    else:
        result = finalize(args.packet, args.reviews, args.out, adjudication_path=args.adjudication)
    print({'output': str(args.out), 'photos': result['plannedImages'], 'status': result.get('status', 'awaiting-review'),
           'modelInferencePerformed': False, 'operationalReady': False})
