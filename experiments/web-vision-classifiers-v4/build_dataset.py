"""Extract inspected v4 holdout boards and freeze evaluation plus exposed diagnostics."""
from pathlib import Path
from PIL import Image
import collections
import datetime
import hashlib
import json

ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / '.local/vision-classifiers-v4/dataset'
AXES = ['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing']


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def save(path, value):
    with path.open('x') as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write('\n')


def main():
    definitions_path = LOCAL / 'boards/definitions.json'
    definitions = json.loads(definitions_path.read_text())
    inspection_path = LOCAL / 'inspection-final.json'
    inspection = json.loads(inspection_path.read_text())
    resolution = json.loads((LOCAL / 'label-resolution.json').read_text())
    for receipt in resolution['sourceInspections']:
        assert sha(receipt['path']) == receipt['sha256']
    assert resolution['modelOutputsUsed'] is False
    created = datetime.datetime.now(datetime.timezone.utc).isoformat()
    (LOCAL / 'samples').mkdir(exist_ok=True)
    samples, groups = [], []
    for board in definitions:
        bid = board['boardId']
        board_path = LOCAL / 'boards' / f'{bid}.png'
        audit = inspection[bid]
        assert audit['inspectedCells'] == list(range(1, 9)) and not audit['modelOutputsUsed']
        assert sha(board_path) == audit['boardSha256']
        assert sha(board['promptPath']) == board['promptSha256']
        image = Image.open(board_path).convert('RGB')
        width, height = image.size
        groups.append({**board, 'path': str(board_path), 'sha256': sha(board_path), 'nativeSize': [width, height]})
        for cell in board['cells']:
            index = cell['index']
            row, column = divmod(index - 1, 2)
            box = [column * width // 2 + 2, row * height // 4 + 2,
                   (column + 1) * width // 2 - 2, (row + 1) * height // 4 - 2]
            sample_id = f'v4-{bid}-{index:02d}'
            path = LOCAL / 'samples' / f'{sample_id}.png'
            assert not path.exists()
            image.crop(box).save(path)
            labels = dict(cell['expectedLabels'])
            labels.update(audit['labelOverrides'].get(str(index), {}))
            assert all(labels[axis] in ['yes', 'no', 'unknown'] for axis in AXES)
            samples.append({
                'sampleId': sample_id, 'split': 'evaluation', 'evaluationRole': 'test',
                'groupId': board['groupId'], 'viewCategory': board['viewCategory'],
                'path': str(path), 'sha256': sha(path), 'bytes': path.stat().st_size,
                'labels': labels, 'labelSource': 'synthetic-two-agent-pixel-inspection',
                'humanReviewed': False, 'sourceBoardSha256': sha(board_path),
                'extractionBox': box, 'nativeSize': [box[2] - box[0], box[3] - box[1]],
                'scenario': cell['scenario'], 'inspectionNotes': audit['notes'][index - 1],
                'labelFrozenAt': created,
            })
    assert len(samples) == 48
    previous_path = ROOT / '.local/vision-classifiers-v3/dataset/evaluation-and-diagnostics.json'
    previous = json.loads(previous_path.read_text())
    assert len(previous['samples']) == 156
    diagnostics = []
    for sample in previous['samples']:
        diagnostics.append(dict(
            sample,
            originalV3Split=sample['split'],
            originalV3EvaluationRole=sample['evaluationRole'],
            split='external-human' if sample['split'] == 'external-human' else 'external-synthetic',
            evaluationRole='diagnostic',
            diagnosticKind='prior-v3-test' if sample['evaluationRole'] == 'test' else sample['diagnosticKind'],
        ))
    trainval_path = LOCAL / 'trainval-manifest.json'
    trainval = json.loads(trainval_path.read_text())['samples']
    all_rows = [*trainval, *samples, *diagnostics]
    assert len(all_rows) == 388
    for key in ['sampleId', 'sha256', 'path']:
        assert len({sample[key] for sample in all_rows}) == len(all_rows), key
    for sample in all_rows:
        assert sha(sample['path']) == sample['sha256']
    cohorts = [trainval, samples, diagnostics]
    for i, cohort in enumerate(cohorts):
        for other in cohorts[i + 1:]:
            for key in ['sampleId', 'sha256', 'groupId', 'sourceBoardSha256', 'path']:
                assert not {s[key] for s in cohort if s.get(key)} & {s[key] for s in other if s.get(key)}, key
    coverage = {}
    for view in ['front', 'offset', 'scale']:
        rows = [sample for sample in samples if sample['viewCategory'] == view]
        assert len(rows) == 16
        coverage[view] = {axis: dict(collections.Counter(s['labels'][axis] for s in rows)) for axis in AXES}
        for axis in AXES[1:]:
            assert all(coverage[view][axis].get(label, 0) >= 4 for label in ['yes', 'no']), (view, axis)
    for axis in AXES[2:]:
        assert all(sum(s['labels'][axis] == label for s in samples) >= 12 for label in ['yes', 'no'])
    path = LOCAL / 'evaluation-and-diagnostics.json'
    save(path, {
        'schemaVersion': 1, 'datasetId': 'study-room-behavior-v4-evaluation-and-diagnostics',
        'createdAt': created, 'axes': AXES,
        'referenceLimitations': [
            'Test48 are fictional-adult synthetic photos from six separate generation calls; within-family samples are correlated.',
            'Labels were fixed using two agent pixel inspections; these are not human-reviewed student field ground truth.',
            'View categories are nominal generation requests, not calibrated physical camera angles.',
            'Prior156 have been repeatedly exposed and are diagnostics only; prior real4 are not an independent test.',
            'All ambiguous axes remain unknown; no sample was removed after a model prediction.',
        ],
        'groupSources': groups, 'samples': [*samples, *diagnostics],
    })
    seal = {
        'createdAt': created, 'newPhotos': 48, 'newFamilies': 6,
        'diagnosticPhotos': 156, 'uniqueUnionPhotos': 388, 'coverage': coverage,
        'modelOutputsUsedForLabels': False, 'crossCohortIntersections': 0,
        'records': {name: {'path': str(p), 'sha256': sha(p)} for name, p in {
            'builder': Path(__file__), 'definitions': definitions_path, 'inspection': inspection_path,
            'resolution': LOCAL / 'label-resolution.json', 'trainval': trainval_path,
            'previousEvaluation': previous_path, 'evaluation': path,
        }.items()},
    }
    save(LOCAL / 'dataset-seal.json', seal)
    print(json.dumps(seal, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
