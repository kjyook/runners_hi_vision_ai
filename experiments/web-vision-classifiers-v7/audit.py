"""Recalculate metrics and compare saved native/WASM/WebGPU evidence without fitting."""
import hashlib
import json
import math
import statistics
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[2]
BASE = ROOT / '.local/vision-classifiers-v7'


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def read(path):
    return json.loads(Path(path).read_text())


def decisions(logits, axes, thresholds):
    assert len(logits) == len(axes) and all(math.isfinite(x) for x in logits)
    # Compare in logit space to avoid sigmoid rounding near the threshold.
    return {a: 'yes' if x >= math.log(thresholds[a] / (1 - thresholds[a])) else 'no'
            for a, x in zip(axes, logits)}


def confusion(rows, axis, predictions):
    counts = Counter()
    for r in rows:
        expected, actual = r['labels'][axis], predictions[r['sampleId']][axis]
        if expected == 'unknown':
            counts['unknown'] += 1
        else:
            counts[('tp' if actual == 'yes' else 'fn') if expected == 'yes'
                   else ('fp' if actual == 'yes' else 'tn')] += 1
    result = {k: counts[k] for k in ('tp', 'tn', 'fp', 'fn', 'unknown')}
    result['known'] = sum(counts[k] for k in ('tp', 'tn', 'fp', 'fn'))
    result['correct'] = counts['tp'] + counts['tn']
    result['accuracy'] = result['correct'] / result['known'] if result['known'] else None
    result['recall'] = counts['tp'] / (counts['tp'] + counts['fn']) if counts['tp'] + counts['fn'] else None
    result['specificity'] = counts['tn'] / (counts['tn'] + counts['fp']) if counts['tn'] + counts['fp'] else None
    result['precision'] = counts['tp'] / (counts['tp'] + counts['fp']) if counts['tp'] + counts['fp'] else None
    result['balancedAccuracy'] = (result['recall'] + result['specificity']) / 2 if result['recall'] is not None and result['specificity'] is not None else None
    return result


def close_logits(left, right):
    assert len(left) == len(right)
    assert all(math.isfinite(x) for x in left + right)
    assert all(abs(x - y) <= .001 + .001 * abs(y) for x, y in zip(left, right))
    return max(abs(x - y) for x, y in zip(left, right))


def p95(values):
    values = sorted(values)
    position = .95 * (len(values) - 1)
    low, high = math.floor(position), math.ceil(position)
    return values[low] + (values[high] - values[low]) * (position - low)


def main():
    selection = read(BASE / 'training/run1/selection.json')
    prefit = read(BASE / 'training/run1/pre-fit-seal.json')
    seal = read(BASE / 'dataset/seal.json')
    evaluation = read(BASE / 'evaluation/result.json')
    dataset = read(BASE / 'dataset/evaluation.json')
    trainval = read(BASE / 'dataset/trainval.json')
    axes, thresholds = selection['axes'], selection['thresholds']
    assert all(thresholds[a] == .5 for a in axes[:4])
    assert prefit['at'] < selection['selectedAt'] < evaluation['at']
    for info in (prefit['manifest'], prefit['protocol'], prefit['baselineCheckpoint'], prefit['baselineOnnx'],
                 selection['checkpoint'], selection['onnx'], evaluation['dataset'], evaluation['selection']):
        assert sha(info['path']) == info['sha256']
    for path, digest in prefit['source'].items():
        assert sha(ROOT / path) == digest
    assert sha(BASE / 'dataset/trainval.json') == seal['trainvalSha256']
    assert sha(BASE / 'dataset/evaluation.json') == seal['evaluationSha256']
    assert sha(BASE / 'dataset/pixel-review.json') == seal['pixelReviewSha256']
    all_samples = trainval['samples'] + dataset['samples']
    for key in ('sampleId', 'sha256', 'decodedRgbSha256'):
        assert len({s[key] for s in all_samples}) == len(all_samples), f'Duplicate {key}'
    groups = {}
    for s in all_samples:
        assert groups.setdefault(s['groupId'], s['split']) == s['split']
        assert sha(s['path']) == s['sha256']
        with Image.open(s['path']) as img:
            rgb = img.convert('RGB')
            payload = f'RGB:{rgb.width}x{rgb.height}:'.encode() + rgb.tobytes()
            assert hashlib.sha256(payload).hexdigest() == s['decodedRgbSha256']
    rows = evaluation['rows']
    assert len(rows) == len(dataset['samples']) == 264
    for actual, expected in zip(rows, dataset['samples']):
        assert all(actual[k] == v for k, v in expected.items())
    old = {r['sampleId']: decisions(r['baselineOnnxLogits'], axes[:4], thresholds) for r in rows}
    new = {r['sampleId']: decisions(r['v7OnnxLogits'], axes, thresholds) for r in rows}
    native_max = 0
    for r in rows:
        key = r['sampleId']
        assert r['baselineLogits'] == r['v7Logits'][:4]
        assert old[key] == {a: new[key][a] for a in axes[:4]}
        assert decisions(r['v7Logits'], axes, thresholds) == new[key]
        assert decisions(r['baselineLogits'], axes[:4], thresholds) == old[key]
        native_max = max(native_max, close_logits(r['v7Logits'], r['v7OnnxLogits']),
                         close_logits(r['baselineLogits'], r['baselineOnnxLogits']))
    cohorts = {}
    for name in dict.fromkeys(r['cohort'] for r in rows):
        subset = [r for r in rows if r['cohort'] == name]
        before = {a: confusion(subset, a, old) for a in axes[:4]}
        after = {a: confusion(subset, a, new) for a in axes}
        for a in axes[:4]:
            assert before[a] == after[a]
        for a, metrics in after.items():
            for k in ('known', 'unknown', 'correct', 'tp', 'tn', 'fp', 'fn', 'balancedAccuracy'):
                assert metrics[k] == evaluation['cohorts'][name]['v7'][a][k]
        cohorts[name] = {'photos': len(subset), 'v6': before, 'v7': after}
    new_rows = [r for r in rows if r['cohort'] == 'new-test48']
    scenes = {scene: confusion([r for r in new_rows if r['scenario'] == scene], 'desk_resting', new)
              for scene in sorted({r['scenario'] for r in new_rows})}
    errors = [{k: r[k] for k in ('sampleId', 'scenario', 'path', 'labels', 'v7OnnxLogits')}
              for r in new_rows if new[r['sampleId']]['desk_resting'] != r['labels']['desk_resting']]
    web = {}
    evidence = {str((BASE / 'evaluation/result.json').relative_to(ROOT)): sha(BASE / 'evaluation/result.json')}
    for provider in ('wasm', 'webgpu'):
        path = BASE / f'web/results/{provider}.json'
        data = read(path)
        evidence[str(path.relative_to(ROOT))] = sha(path)
        assert data['provider'] == provider and data['experiment'] == 'v7-desk-resting'
        assert data['at'] > evaluation['at']
        assert data['visibleAtStart'] == data['visibleAtEnd'] == 'visible' and data['visibility'] == []
        for source, digest in data['source'].items():
            assert sha(ROOT / source) == digest
        by_key = {(r['modelId'], r['sampleId']): r for r in data['rows']}
        assert len(data['rows']) == len(by_key) == 528
        assert set(by_key) == {(m, r['sampleId']) for m in ('v6', 'v7') for r in rows}
        assert {p['modelId'] for p in data['preparations']} == {'v6', 'v7'}
        assert len(data['preparations']) == 2 and all(p['warmups'] == 2 for p in data['preparations'])
        maximum = 0
        for r in rows:
            for model, count, reference, predictions, model_sha in (
                ('v6', 4, 'baselineOnnxLogits', old, prefit['baselineOnnx']['sha256']),
                ('v7', 5, 'v7OnnxLogits', new, selection['onnx']['sha256'])):
                actual = by_key[model, r['sampleId']]
                assert actual['provider'] == provider and actual['cohort'] == r['cohort']
                assert actual['sampleSha256'] == r['sha256'] and actual['inputSha256'] == r['inputSha256']
                assert actual['modelSha256'] == model_sha
                assert decisions(actual['logits'], axes[:count], thresholds) == predictions[r['sampleId']] == actual['observations']
                maximum = max(maximum, close_logits(actual['logits'], r[reference]))
                assert 0 <= actual['inferenceMs'] <= actual['totalMs'] and math.isfinite(actual['totalMs'])
        timing = {}
        for model in ('v6', 'v7'):
            model_rows = [r for r in data['rows'] if r['modelId'] == model]
            timing[model] = {'samples': len(model_rows)}
            for key in ('inferenceMs', 'totalMs'):
                values = [r[key] for r in model_rows]
                timing[model][key] = {'median': statistics.median(values), 'p95': p95(values)}
        web[provider] = {'rows': len(data['rows']), 'environment': data['environment'],
                         'preparations': data['preparations'], 'timing': timing,
                         'maximumAbsoluteLogitDifferenceToNativeOnnx': maximum,
                         'nativeDecisionDifferences': 0, 'legacyFourDecisionDifferences': 0,
                         'inputHashesMatch': True, 'visibleThroughout': True}
    result = {'at': datetime.now(timezone.utc).isoformat(), 'status': 'passed',
              'verification': 'Parent self-check; not an independent verifier/reviewer approval.',
              'sourceSealMatches': True, 'datasetPhotoAndFamilySeparation': True,
              'nativeOnnxMaximumAbsoluteLogitDifference': native_max,
              'nativeDecisionDifferences': 0, 'legacyFourDecisionDifferences': 0,
              'cohorts': cohorts, 'newDeskRestingByScene': scenes, 'newDeskRestingErrors': errors,
              'web': web, 'evidenceSha256': evidence,
              'baselineOnnxBytes': prefit['baselineOnnx']['bytes'], 'v7OnnxBytes': selection['onnx']['bytes'],
              'onnxBytesIncrease': selection['onnx']['bytes'] - prefit['baselineOnnx']['bytes'],
              'scriptSha256': sha(__file__)}
    target = BASE / 'evaluation/audit.json'
    with target.open('x') as f:
        json.dump(result, f, ensure_ascii=False, indent=2, allow_nan=False)
    print(json.dumps({k: v for k, v in result.items() if k not in ('cohorts', 'evidenceSha256')}, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
