"""Independent recount of saved evidence; never fits or selects a model."""
import hashlib
import json
import math
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[2]
BASE = ROOT / '.local/vision-classifiers-v8'
AXES = ['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing', 'desk_resting']
VARIANTS = ['A-full', 'B-roi', 'C-roi-gate', 'D-trained-roi-gate', 'E-trained-roi', 'F-trained-full']


def read(path):
    return json.loads(Path(path).read_text())


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def decide(logits, gate=None, thresholds=None):
    assert len(logits) == 5 and all(math.isfinite(x) for x in logits)
    result = dict(zip(AXES, ['yes' if x >= 0 else 'no' for x in logits]))
    if gate is not None:
        assert len(gate) == 5 and all(math.isfinite(x) for x in gate)
        visible = [x >= math.log(thresholds[a] / (1 - thresholds[a])) for a, x in zip(AXES, gate)]
        result = {a: result[a] if visible[0] and visible[i] else 'unknown' for i, a in enumerate(AXES)}
    return result


def variants(row, thresholds):
    f, r = row['fullLogits'], row['roiLogits']
    assert len(f) == len(r) == 15
    return dict(zip(VARIANTS, [decide(f[:5]), decide(r[:5]), decide(r[:5], r[10:], thresholds),
                              decide(r[5:10], r[10:], thresholds), decide(r[5:10]), decide(f[5:10])]))


def recount(rows, variant, axis):
    truth_and_prediction = Counter((r['labels'][axis], r['predictions'][variant][axis]) for r in rows)
    observability = Counter((r['observableForVariant'][variant][axis], r['predictions'][variant][axis] == 'unknown') for r in rows)
    tp, tn = truth_and_prediction['yes', 'yes'], truth_and_prediction['no', 'no']
    fp, fn = truth_and_prediction['no', 'yes'], truth_and_prediction['yes', 'no']
    pa, na = truth_and_prediction['yes', 'unknown'], truth_and_prediction['no', 'unknown']
    known = tp + tn + fp + fn + pa + na
    observable = observability[True, False] + observability[True, True]
    unavailable = observability[False, False] + observability[False, True]
    return dict(known=known, unknownTruth=len(rows)-known, correct=tp+tn, incorrect=fp+fn, abstained=pa+na,
                tp=tp, tn=tn, fp=fp, fn=fn, positives=tp+fn+pa, negatives=tn+fp+na,
                positiveAbstained=pa, negativeAbstained=na, observableTotal=observable,
                observableAccepted=observability[True, False], unobservableTotal=unavailable,
                unobservableRejected=observability[False, True], unobservableAccepted=observability[False, False],
                coverage=observability[True, False]/observable if observable else None,
                unobservableRejectRate=observability[False, True]/unavailable if unavailable else None)


def close(left, right):
    assert len(left) == len(right) and all(math.isfinite(x) for x in left + right)
    assert all(abs(x-y) <= .001 + .001*abs(y) for x, y in zip(left, right))
    return max(abs(x-y) for x, y in zip(left, right))


def main():
    selection = read(BASE/'training/run1/selection.json')
    prefit = read(BASE/'training/run1/pre-fit.json')
    seal = read(BASE/'dataset/seal.json')
    definitions = read(BASE/'dataset/definitions.json')
    evaluation = read(BASE/'evaluation/result.json')
    data = read(BASE/'dataset/evaluation.json')
    trainval = read(BASE/'dataset/trainval.json')
    diagnostic = read(BASE/'dataset/diagnostic.json')
    assert definitions['at'] < seal['at'] < prefit['at'] < selection['selectedAt'] < evaluation['at']
    for info in [prefit['manifest'], prefit['baseline'], prefit['protocol'], selection['checkpoint'],
                 selection['onnx'], selection['manifest'], evaluation['selection'], evaluation['dataset']]:
        assert sha(info['path']) == info['sha256']
    for path, digest in prefit['sources'].items():
        assert sha(ROOT/path) == digest
    for name in ('trainval', 'evaluation', 'diagnostic'):
        assert sha(BASE/f'dataset/{name}.json') == seal[name+'Sha256']
    protocol = read(BASE/'archive/protocol-amendment.json')
    assert protocol['reconstructedInitial']['sha256'] == definitions['protocolSha256']
    assert protocol['preFitVersion']['sha256'] == prefit['protocol']['sha256']
    for key in ('reconstructedInitial', 'preFitVersion'):
        assert sha(protocol[key]['path']) == protocol[key]['sha256']

    samples = trainval['samples'] + data['samples'] + diagnostic['samples']
    assert len(samples) == 600
    for key in ('sampleId', 'sha256', 'decodedRgbSha256'):
        assert len({s[key] for s in samples}) == len(samples), key
    groups = {}
    for sample in samples:
        assert groups.setdefault(sample['groupId'], sample['split']) == sample['split']
        assert sha(sample['path']) == sample['sha256']
        with Image.open(sample['path']) as im:
            rgb = im.convert('RGB')
            assert hashlib.sha256(f'RGB:{rgb.width}x{rgb.height}:'.encode()+rgb.tobytes()).hexdigest() == sample['decodedRgbSha256']
    reviews = {}
    by_id = {s['sampleId']: s for s in samples}
    for board in definitions['boards']:
        bid = board['boardId']; review = read(BASE/f'dataset/reviews/{bid}.json')
        assert review['at'] < seal['at'] and review['modelPredictionsSeen'] is False
        assert review['inspectedCells'] == 16 and review['roiInspected'] is True
        assert sha(BASE/f'dataset/boards/{bid}.png') == review['sourceSha256']
        for cell in board['scenes']:
            row = by_id[f"v8-{bid}-{cell['index']:02d}"]
            inspected = review['cells'][str(cell['index'])]
            assert row['split'] == board['split'] and row['groupId'] == board['groupId']
            assert row['scenario'] == cell['scenario'] == inspected['scenario']
            for key in ('labels', 'observable', 'roiObservable'):
                assert row[key] == inspected[key]
        reviews[bid] = {'sha256': sha(BASE/f'dataset/reviews/{bid}.json'), 'at': review['at']}
    features = read(BASE/'training/run1/feature-provenance.json')
    assert len(features['train']) == 608 and len(features['validation']) == 56
    for phase in ('train', 'validation'):
        allowed = {s['sampleId'] for s in trainval['samples'] if s['split'] == phase}
        assert {r['sampleId'] for r in features[phase]} == allowed
        assert not allowed & {s['sampleId'] for s in data['samples']+diagnostic['samples']}

    rows = evaluation['rows']; thresholds = selection['gateThresholds']
    assert len(rows) == len(data['samples']) == 328
    for actual, expected in zip(rows, data['samples']):
        assert all(actual[k] == v for k, v in expected.items())
        assert variants(actual, thresholds) == actual['predictions']
        close(actual['fullLogits'][:5], actual['v7ReferenceLogits'])
        assert decide(actual['v7ReferenceLogits']) == actual['predictions']['A-full']
    for group_type, key in (('cohorts', 'cohort'), ('scenarios', 'scenario')):
        for name, group in evaluation[group_type].items():
            subset = [r for r in rows if r[key] == name and (group_type == 'cohorts' or r['cohort'] == 'new-test')]
            assert len(subset) == group['photos']
            for variant in VARIANTS:
                for axis in AXES:
                    assert recount(subset, variant, axis) == group['metrics'][variant][axis]

    old_path = ROOT/'.local/vision-classifiers-v7/evaluation/result.json'
    old = read(old_path); old_rows = {r['sampleId']: r for r in old['rows']}
    historical = [r for r in rows if r['cohort'] != 'new-test']
    assert len(historical) == len(old_rows) == 264
    for row in historical:
        original = old_rows[row['sampleId']]
        assert row['labels'] == original['labels'] and row['sha256'] == original['sha256']
        assert row['fullInputSha256'] == original['inputSha256']
        assert row['predictions']['A-full'] == decide(original['v7OnnxLogits'])
        close(row['v7ReferenceLogits'], original['v7OnnxLogits'])
    changes = {}
    for cohort in old['cohorts']:
        subset = [r for r in historical if r['cohort'] == cohort]
        changes[cohort] = {v: {a: sum(r['predictions'][v][a] != r['predictions']['A-full'][a] for r in subset)
                               for a in AXES} for v in VARIANTS}

    browser = {}; evidence = {str(old_path.relative_to(ROOT)): sha(old_path)}
    for provider in ('wasm', 'webgpu'):
        path = BASE/f'web/results/{provider}.json'; web = read(path)
        assert web['provider'] == provider and web['experiment'] == 'v8-robustness'
        assert web['modelSha256'] == selection['onnx']['sha256'] and web['warmups'] == 2
        assert web['at'] > evaluation['at']
        for path_key, digest in web['source'].items():
            assert sha(ROOT/path_key) == digest
        web_rows = {r['sampleId']: r for r in web['rows']}
        assert len(web['rows']) == len(web_rows) == 328 and set(web_rows) == {r['sampleId'] for r in rows}
        maximum = 0
        for row in rows:
            actual = web_rows[row['sampleId']]
            assert actual['sampleSha256'] == row['sha256']
            for view in ('full', 'roi'):
                assert actual[view+'InputSha256'] == row[view+'InputSha256']
                maximum = max(maximum, close(actual[view+'Logits'], row[view+'Logits']))
            assert variants(actual, thresholds) == actual['predictions'] == row['predictions']
        browser[provider] = {'photos': 328, 'imageInferences': 656, 'decisionsCompared': 328*6*5,
                             'predictionDifferences': 0, 'inputHashesMatch': True,
                             'maxAbsoluteLogitDifference': maximum, 'environment': web['environment'],
                             'visibleAtStart': web['visibleAtStart'], 'visibleAtEnd': web['visibleAtEnd'],
                             'visibilityEvents': web['visibility']}
        evidence[str(path.relative_to(ROOT))] = sha(path)
    for path in [BASE/'evaluation/result.json', BASE/'training/run1/selection.json', BASE/'dataset/seal.json']:
        evidence[str(path.relative_to(ROOT))] = sha(path)
    result = {'at': datetime.now(timezone.utc).isoformat(), 'status': 'passed',
              'verification': 'Parent self-check only; no independent reviewer/verifier approval.',
              'modelQualityApproved': False, 'datasetAndFamilySeparation': True, 'photosVerified': len(samples),
              'trainingSourcesUnchanged': True, 'originalV7PredictionsPreserved': True,
              'countsIndependentlyRecalculated': True, 'reviews': reviews,
              'historicalPredictionChanges': changes, 'browser': browser,
              'evidenceSha256': evidence, 'scriptSha256': sha(__file__)}
    with (BASE/'evaluation/audit.json').open('x') as f:
        json.dump(result, f, ensure_ascii=False, indent=2, allow_nan=False)
    print(json.dumps({k: v for k, v in result.items() if k not in ('reviews', 'historicalPredictionChanges', 'evidenceSha256')}, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
