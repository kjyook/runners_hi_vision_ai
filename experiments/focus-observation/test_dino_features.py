import unittest

import numpy as np
from PIL import Image
import torch

from dino_features import prepare_image, pool_tokens, state_hash


class DinoFeatureTests(unittest.TestCase):
    def test_pool_excludes_registers_and_keeps_cls_and_patch_mean_separate(self):
        tokens = torch.zeros(2, 261, 384)
        tokens[:, 0, 0] = 3.
        tokens[:, 1:5, 2] = 10000.
        tokens[:, 5:, 1] = 4.
        actual = pool_tokens(tokens)
        self.assertEqual(actual.shape, (2, 768))
        expected = torch.zeros_like(actual)
        expected[:, 0] = expected[:, 385] = 1.
        torch.testing.assert_close(actual, expected)

    def test_unusable_tokens_are_rejected_not_silently_normalized(self):
        for tokens, prefix in ((torch.zeros(1, 261, 384), 5),
                               (torch.ones(1, 261, 384), 1),
                               (torch.ones(1, 257, 384), 5),
                               (torch.full((1, 261, 384), float('nan')), 5)):
            with self.assertRaises(ValueError):
                pool_tokens(tokens, prefix)

    def test_letterbox_preserves_edges_and_uses_dino_normalization(self):
        image = Image.new('RGB', (200, 100), (255, 0, 0))
        inputs, metadata = prepare_image(image)
        self.assertEqual(tuple(inputs.shape), (2, 3, 256, 256))
        self.assertEqual(metadata['views']['full']['paddingTopLeft'], [64, 0])
        self.assertEqual(metadata['roiPixelBox'], [30, 0, 170, 100])
        for x in (0, 255):
            np.testing.assert_allclose(inputs[0, :, 128, x],
                                       [(1-.485)/.229, (0-.456)/.224, (0-.406)/.225], atol=2e-7, rtol=0)
        np.testing.assert_allclose(inputs[0, :, 0, 0],
                                   (114/255-np.array([.485, .456, .406]))/np.array([.229, .224, .225]),
                                   atol=2e-7, rtol=0)

    def test_exif_is_applied_before_roi_geometry(self):
        image = Image.new('RGB', (100, 200), (30, 40, 50))
        image.getexif()[274] = 6
        _, metadata = prepare_image(image)
        self.assertEqual(metadata['decodedRgbSize'], [200, 100])
        self.assertEqual(metadata['roiPixelBox'], [30, 0, 170, 100])
        with self.assertRaises(ValueError):
            prepare_image(Image.new('RGB', (1, 30)))

    def test_frozen_state_audit_includes_buffers(self):
        model = torch.nn.Linear(2, 2)
        model.register_buffer('example', torch.tensor(1))
        before = state_hash(model)
        model.eval()
        self.assertEqual(state_hash(model), before)
        model.example.add_(1)
        self.assertNotEqual(state_hash(model), before)


if __name__ == '__main__':
    unittest.main()
