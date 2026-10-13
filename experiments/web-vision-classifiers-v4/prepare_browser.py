"""Bind the pre-test validation selection to an immutable v4 browser manifest."""
from copy import deepcopy
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / '.local/vision-classifiers-v4'
OUT = LOCAL / 'integration'


def record(path):
    data = path.read_bytes()
    return {'path': str(path), 'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()}


def write(name, value):
    path = OUT / name
    with path.open('x') as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write('\n')
    return record(path)


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    run = LOCAL / 'training/run1'
    seal_path = run / 'selection-seal.json'
    seal = json.loads(seal_path.read_text())
    selection_path = Path(seal['selection']['path'])
    assert record(selection_path)['sha256'] == seal['selection']['sha256']
    selection = json.loads(selection_path.read_text())
    assert not seal['heldoutInferencePerformed'] and not selection['heldoutInferencePerformed']
    export_path = run / 'export/manifest.json'
    assert record(export_path)['sha256'] == selection['modelManifest']['sha256']
    export = json.loads(export_path.read_text())
    models = [deepcopy(m) for m in export['models'] if m['modelId'] == selection['reportModelId']]
    assert len(models) == 1
    model = models[0]
    assert model['calibration']['split'] == 'validation'
    assert model['calibration']['selectionCohort'] == 'reused v3 validation24 only'
    assert model['metadata']['reportOnly'] == selection['reportOnly']
    original = Path(model['onnx']['path'])
    assert record(original)['sha256'] == model['onnx']['sha256']
    copied = OUT / 'models' / original.name
    copied.parent.mkdir(exist_ok=True)
    assert not copied.exists()
    shutil.copyfile(original, copied)
    assert record(copied)['sha256'] == model['onnx']['sha256']
    model['onnx']['path'] = str(copied)
    parity_path = LOCAL / 'planning/parity-criteria.json'
    assert record(parity_path)['sha256'] == selection['parityCriteria']['sha256']
    model['parity'] = json.loads(parity_path.read_text())
    model_manifest = write('model-manifest.json', {
        'schemaVersion': 1, 'models': models,
        'sourceExportManifest': record(export_path), 'sourceSelection': record(selection_path),
        'sourceSelectionSeal': record(seal_path), 'sourceParityCriteria': record(parity_path),
        'reportOnly': selection['reportOnly'],
        'normalization': 'Only ONNX path changed; original weights, thresholds and calibration unchanged',
    })
    dataset_path = LOCAL / 'dataset/evaluation-and-diagnostics.json'
    dataset = json.loads(dataset_path.read_text())
    assert len(dataset['samples']) == 204
    assert sum(s['evaluationRole'] == 'test' for s in dataset['samples']) == 48
    dataset_copy = OUT / 'evaluation-and-diagnostics.json'
    with dataset_copy.open('xb') as stream:
        stream.write(dataset_path.read_bytes())
    assert record(dataset_copy)['sha256'] == record(dataset_path)['sha256']
    plan_record = write('browser-plan.json', {
        'createdAt': datetime.now(timezone.utc).isoformat(),
        'status': 'frozen_before_v4_browser_execution',
        'modelManifest': model_manifest, 'datasetManifest': record(dataset_copy),
        'selection': record(selection_path), 'selectionSeal': record(seal_path),
        'parityCriteria': record(parity_path), 'modelId': model['modelId'],
        'selectionAvailable': selection['selectionAvailable'], 'reportOnly': selection['reportOnly'],
        'uniquePhotos': 204, 'newTestPhotos': 48, 'diagnosticPhotos': 156,
        'repetitions': 3, 'warmupsPerBatch': 2,
        'batches': [
            {'sequenceIndex': 1, 'batchLabel': 'v4-selected-wasm', 'provider': 'wasm', 'required': True},
            {'sequenceIndex': 2, 'batchLabel': 'v4-selected-webgpu', 'provider': 'webgpu', 'required': False},
        ],
        'timingConditions': 'No concurrent model training/native inference; one Worker/session; sequential batches',
        'interpretation': 'Desktop research; repeated photos are not independent samples; no tablet claim',
        'cpuDevice': 'Apple M5 Pro; physical RAM24 GiB previously observed via sysctl',
        'actualStudentTablet': False,
    })
    print(json.dumps({'status': 'prepared', 'plan': plan_record, 'model': model['onnx'], 'dataset': record(dataset_copy)}))


if __name__ == '__main__':
    main()
