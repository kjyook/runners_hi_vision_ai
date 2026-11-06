import copy
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np

import combined_features as combined
import dino_features as dino
import encoder_features as encoder


class CombinedFeatureTests(unittest.TestCase):
    def caches(self):
        rows = [{'index': i, 'sampleId': f'fixture-{i}', 'sha256': str(i)*64,
                 'path': f'/fixture/{i}.png', 'aPredictions': dict.fromkeys(encoder.AXES, 'unknown')}
                for i in range(2)]
        tiny = np.zeros((2, 1024), np.float32)
        dense = np.zeros((2, 1536), np.float32)
        tiny[:, 0] = tiny[:, 512] = 1.
        dense[:, [2, 386, 770, 1154]] = 1.
        logits = np.arange(136, dtype=np.float32).reshape(2, 68)
        def cache(values, pipeline):
            return {'directory': Path('/fixture'), 'index': {'rows': copy.deepcopy(rows),
                    'featureDimension': values.shape[1], 'featurePipeline': pipeline},
                    'features': values, 'logits': logits.copy(), 'sources': {}}
        return cache(tiny, encoder.tiny_pipeline()), cache(dense, dino.pipeline({'fixture': '1'}))

    def test_both_feature_blocks_and_a_metadata_stay_identical(self):
        tiny, dense = self.caches()
        dense['index']['rows'][0]['dinoViews'] = {'fixture': True}
        values, rows, contract = combined.combine(tiny, dense)
        self.assertEqual(values.shape, (2, 2560))
        np.testing.assert_array_equal(values[:, :1024], tiny['features'])
        np.testing.assert_array_equal(values[:, 1024:], dense['features'])
        self.assertEqual(rows, dense['index']['rows'])
        self.assertEqual(contract['afterConcatenationNormalization'], 'none')
        rows[0]['aPredictions'][encoder.AXES[0]] = 'yes'
        self.assertEqual(dense['index']['rows'][0]['aPredictions'][encoder.AXES[0]], 'unknown')

    def test_mismatched_order_image_or_a_is_rejected(self):
        mutations = [lambda d: d['index']['rows'].reverse(),
                     lambda d: d['index']['rows'][0].update(sha256='a'*64),
                     lambda d: d['logits'].__setitem__((0, 0), 100.),
                     lambda d: d['index']['rows'][0]['aPredictions'].update(person_visible='yes')]
        for mutate in mutations:
            tiny, dense = self.caches()
            mutate(dense)
            with self.assertRaises(ValueError):
                combined.combine(tiny, dense)

    def test_wrong_model_or_broken_feature_norm_is_rejected(self):
        mutations = [lambda d: d['index']['featurePipeline'].update(modelSha256='bad'),
                     lambda d: d['features'].__setitem__((0, 2), 0.),
                     lambda d: d['features'].__setitem__((0, 5), np.nan)]
        for mutate in mutations:
            tiny, dense = self.caches()
            mutate(dense)
            with self.assertRaises(ValueError):
                combined.combine(tiny, dense)

    def test_failed_join_does_not_publish_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tiny, dense = self.caches()
            dense['index']['rows'].reverse()
            with patch.object(encoder, 'OUTPUT_ROOT', root), \
                 patch.object(encoder, 'load_cache', side_effect=[tiny, dense]):
                with self.assertRaises(ValueError):
                    combined.run(root/'tiny', root/'dense', root/'out')
            self.assertTrue((root/'out/failure.json').exists())
            self.assertFalse((root/'out/index.json').exists())


if __name__ == '__main__':
    unittest.main()
