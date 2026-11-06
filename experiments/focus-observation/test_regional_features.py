import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import numpy as np
from PIL import Image

import encoder_features as encoder
import regional_features as regional


class RegionalFeatureTests(unittest.TestCase):
    def test_corners_coverage_overlap_and_exif_orientation(self):
        pixels = np.zeros((9, 11, 3), np.uint8)
        pixels[0, 0] = (255, 0, 0)
        pixels[-1, -1] = (0, 255, 0)
        image = Image.fromarray(pixels)
        views = regional.regions(image)
        coverage = np.zeros((9, 11), int)
        for _, (x0, y0, x1, y1), crop in views:
            coverage[y0:y1, x0:x1] += 1
            np.testing.assert_array_equal(np.asarray(crop), pixels[y0:y1, x0:x1])
        self.assertTrue((coverage >= 1).all())
        self.assertEqual(coverage[4, 5], 4)
        self.assertEqual(views[0][2].getpixel((0, 0)), (255, 0, 0))
        image.getexif()[274] = 3
        rotated = regional.regions(image)
        self.assertEqual(rotated[0][2].getpixel((0, 0)), (0, 255, 0))
        self.assertEqual(rotated[-1][2].getpixel((rotated[-1][2].width-1, rotated[-1][2].height-1)), (255, 0, 0))

    def test_degenerate_image_is_not_fabricated_as_a_valid_view(self):
        for size in ((1, 8), (8, 1)):
            with self.assertRaises(ValueError):
                regional.regions(Image.new('RGB', size))

    def extract_fixture(self, directory, bad=False):
        source = directory/'source.png'
        Image.new('RGB', (10, 8), (200, 100, 50)).save(source)
        prefix = np.zeros((1, 1024), np.float32)
        prefix[:, 0] = prefix[:, 512] = 1.
        logits = np.arange(68, dtype=np.float32)[None]
        row = {'index': 0, 'sampleId': 'fixture', 'path': str(source),
               'aPredictions': {k: 'unknown' for k in encoder.AXES}}
        cache = {'directory': directory, 'index': {'rows': [row], 'featureDimension': 1024,
                 'featurePipeline': encoder.tiny_pipeline()}, 'features': prefix, 'logits': logits,
                 'sources': {str(source): encoder.sha(source)}}
        class Session:
            calls = 0
            def run(self, _names, inputs):
                self.calls += 1
                if inputs['pixel_values'].shape != (1, 3, 224, 224):
                    raise AssertionError('Wrong model input')
                expected = ((np.array([200, 100, 50], dtype=np.float64)/255.
                             - np.array([.48145466, .4578275, .40821073]))
                            / np.array([.26862954, .26130258, .27577711]))
                np.testing.assert_allclose(inputs['pixel_values'][0, :, 112, 112], expected,
                                           atol=1e-7, rtol=0)
                out = np.zeros((1, 512), np.float32)
                out[0, self.calls] = 1.
                if bad and self.calls == 2:
                    out[0, 0] = np.nan
                return [out]
        session = Session()
        with patch.object(encoder, 'OUTPUT_ROOT', directory), \
             patch.object(encoder, 'load_cache', return_value=cache), \
             patch.object(encoder, 'fixed_sources', return_value={}), \
             patch.object(encoder, 'load_preprocessing', return_value=(lambda a: np.asarray(Image.fromarray(a).resize((224, 224))), None)), \
             patch.object(encoder, 'create_session', return_value=(session, {'fixture': True})):
            regional.run(directory, directory/'out')
        return prefix, logits, row, session

    def test_cache_preserves_original_features_a_and_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp)
            prefix, logits, row, session = self.extract_fixture(p)
            values = np.load(p/'out/features.npy')
            self.assertEqual(values.shape, (1, 3072))
            np.testing.assert_array_equal(values[:, :1024], prefix)
            np.testing.assert_array_equal(np.load(p/'out/a-logits.npy'), logits)
            actual = encoder.read(p/'out/index.json')['rows'][0]
            self.assertEqual(actual['aPredictions'], row['aPredictions'])
            self.assertEqual(list(actual['regionalViews']), [n for n, _ in regional.REGIONS])
            for i in range(4):
                self.assertEqual(int(values[0, 1024+i*512:1024+(i+1)*512].argmax()), i+1)
            self.assertEqual(session.calls, 4)
            self.assertFalse((p/'out/.index.pending.json').exists())

    def test_invalid_model_output_cannot_publish_a_completed_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp)
            with self.assertRaises(ValueError):
                self.extract_fixture(p, bad=True)
            self.assertTrue((p/'out/failure.json').exists())
            self.assertFalse((p/'out/index.json').exists())


if __name__ == '__main__':
    unittest.main()
