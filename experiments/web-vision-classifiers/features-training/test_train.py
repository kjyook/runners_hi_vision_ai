import importlib.util
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np
import onnxruntime as ort
import torch

SPEC = importlib.util.spec_from_file_location("feature_train", Path(__file__).with_name("train.py"))
module = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(module)
torch.set_num_threads(1)


def sample(index, split, feature=None):
    yes = index % 2 == 1
    return {"sampleId": f"{split}-{index}", "split": split, "features": feature if feature is not None else [float(yes)] * 78,
        "labels": dict.fromkeys(module.AXES, "yes" if yes else "no")}


class FeatureTrainingTests(unittest.TestCase):
    def test_actual_batch_contract_rejects_repeats_failed_rows_and_unproved_source_change(self):
        schema_path = Path('.local/vision-classifiers-v1/web-runner/feature-schema.json')
        schema = json.loads(schema_path.read_text())
        records = []
        for split in ['train', 'validation', 'evaluation']:
            for index in [0, 1]:
                row = sample(index, split)
                row.update({'groupId': row['sampleId'], 'sampleSha256': hashlib.sha256(row['sampleId'].encode()).hexdigest(),
                    'labelSource': 'fixture-only', 'runStatus': 'ok', 'phase': 'feature-extraction', 'featureVersion': module.FEATURE_VERSION})
                records.append(row)
        dataset_samples = [{**row, 'sha256': row['sampleSha256']} for row in records]
        batch = {'schemaVersion': 1, 'mode': 'feature-extraction', 'phase': 'feature-extraction', 'provider': 'wasm',
            'status': 'completed', 'sourceUnchanged': True, 'records': records,
            'source': {'featureSchemaSha256': schema['sha256']}, 'environment': {'fixtureOnly': True},
            'dataset': {'samples': dataset_samples, 'datasetId': 'fixture-only', 'originalManifest': {}, 'imageSetSha256': 'fixture-only'},
            'preparation': {'runtime': {'executionProviders': ['wasm'], 'wasmThreads': 1},
                'assets': [{'sha256': digest, 'bytes': byte_count, 'verified': True} for digest, byte_count in module.YOLO_ASSETS.items()]}}
        root = Path('.local/vision-classifiers-v1/web-runner/features-training/tests'); root.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=root) as directory:
            filename = Path(directory) / 'fixture-only-batch.json'
            filename.write_text(json.dumps(batch)); loaded, evidence = module.read_features(filename, schema_path)
            self.assertEqual(len(loaded), 6); self.assertEqual(evidence['sourceChangedPreflightException'], None)
            repeated = copy.deepcopy(batch); repeated['records'].append(repeated['records'][0]); filename.write_text(json.dumps(repeated))
            with self.assertRaisesRegex(ValueError, 'one actual row'):
                module.read_features(filename, schema_path)
            changed = copy.deepcopy(batch); changed['status'] = 'source_changed_during_run'; changed['sourceUnchanged'] = False
            filename.write_text(json.dumps(changed))
            with self.assertRaisesRegex(ValueError, 'unchanged-source'):
                module.read_features(filename, schema_path)
            proof_path = Path('.local/vision-classifiers-v1/web-runner/source-snapshots/d11a7b6a1fd3c93808c50e71c2b03c37420a0abbeb32c618d5d86a84404549f1/reconstruction-evidence.json')
            proof = json.loads(proof_path.read_text())
            changed['source'] = {'files': proof['files'], 'aggregateSha256': proof['actualAggregate'], 'featureSchemaSha256': schema['sha256']}
            changed['sourceAtEnd'] = json.loads((proof_path.parent.parent / proof['currentAggregate'] / 'original-source.json').read_text())
            filename.write_text(json.dumps(changed))
            _, accepted = module.read_features(filename, schema_path, proof_path)
            self.assertFalse(accepted['sourceChangedPreflightException']['performanceMainEvidenceEligible'])
            self.assertTrue(accepted['sourceChangedPreflightException']['commonHelpersOutsideImageValidationUnchanged'])
            forged = copy.deepcopy(proof); forged['unchangedFeaturePathHashes'][0]['afterSha256'] = '0' * 64
            forged_path = Path(directory) / 'forged-proof.json'; forged_path.write_text(json.dumps(forged))
            with self.assertRaisesRegex(ValueError, 'byte-identical'):
                module.read_features(filename, schema_path, forged_path)
            failed = copy.deepcopy(batch); failed['records'][0]['runStatus'] = 'runtime_error'; filename.write_text(json.dumps(failed))
            with self.assertRaisesRegex(ValueError, 'Failed/unexpected'):
                module.read_features(filename, schema_path)

    def test_normalization_never_uses_validation_or_evaluation_values(self):
        train = [sample(0, "train"), sample(1, "train")]
        mean, scale = module.fit_normalization(train + [sample(1, "validation", [900.] * 78), sample(0, "evaluation", [-900.] * 78)])
        np.testing.assert_array_equal(mean.numpy(), [.5] * 78)
        np.testing.assert_array_equal(scale.numpy(), [.5] * 78)
        with self.assertRaisesRegex(ValueError, "No train"):
            module.fit_normalization([sample(1, "validation")])

    def test_unknown_labels_have_no_gradient(self):
        logits = torch.tensor([[0., 99., 0., 0.]], requires_grad=True)
        targets = torch.zeros_like(logits)
        module.masked_loss(logits, targets, torch.tensor([[1., 0., 1., 1.]])).backward()
        self.assertEqual(float(logits.grad[0, 1]), 0.)
        self.assertGreater(float(logits.grad[0, 0]), 0.)

    def test_thresholds_are_validation_only_and_ties_prefer_point_five(self):
        validation = [sample(0, "validation"), sample(1, "validation")]
        thresholds, evidence = module.choose_thresholds(np.array([[-3.] * 4, [3.] * 4]), validation)
        self.assertEqual(thresholds, dict.fromkeys(module.AXES, .5))
        self.assertTrue(evidence["head_down"]["metric"]["bothClassesSupported"])
        with self.assertRaisesRegex(ValueError, "validation only"):
            module.choose_thresholds(np.array([[-3.] * 4, [3.] * 4]), [sample(0, "evaluation"), sample(1, "evaluation")])

    def test_training_rejects_external_rows_and_reports_masked_train_only_fit(self):
        train, validation = [sample(0, "train"), sample(1, "train")], [sample(0, "validation"), sample(1, "validation")]
        mean, scale = module.fit_normalization(train)
        with self.assertRaisesRegex(ValueError, "Only train"):
            module.train_candidate([sample(0, "external-human")], validation, "linear", mean, scale, 20261012, 2, 2)
        model, _, thresholds, training = module.train_candidate(train, validation, "mlp32", mean, scale, 20261012, 4, 2)
        self.assertEqual(training["headParameterCount"], 2660)
        self.assertEqual(training["normalizationFitSplit"], "train only")
        self.assertTrue(training["unknownGroundTruthMasked"])
        self.assertEqual(list(thresholds), module.AXES)
        self.assertEqual(tuple(model(torch.zeros(1, 78)).shape), (1, 4))

    def test_onnx_wrapper_includes_normalization_and_matches_native_smoke(self):
        torch.manual_seed(20261012)
        model = module.NormalizedHead("linear", torch.arange(78).float() / 78, torch.full((78,), .2)).eval()
        values = torch.rand(1, 78)
        root = Path(".local/vision-classifiers-v1/web-runner/features-training/tests")
        root.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=root) as directory:
            export = Path(directory) / "fixture-only.onnx"
            torch.onnx.export(model, values, str(export), input_names=["features"], output_names=["logits"], opset_version=17, dynamo=False)
            session = ort.InferenceSession(str(export), providers=["CPUExecutionProvider"])
            result = session.run(["logits"], {"features": values.numpy()})[0]
            with torch.inference_mode():
                expected = model(values).numpy()
            np.testing.assert_allclose(result, expected, atol=2e-6, rtol=2e-6)
            self.assertEqual(result.shape, (1, 4))


if __name__ == "__main__":
    unittest.main(verbosity=2)
