import unittest

import numpy as np
import torch

from dino_features import pool_tokens
from dino_spatial import combine_views, spatial_vectors, validate_spatial, pipeline, DIMENSIONS


class DinoSpatialTests(unittest.TestCase):
    @staticmethod
    def positioned_tokens():
        tokens = torch.zeros(2, 261, 384)
        tokens[:, 0, 100] = 3.
        tokens[:, 1:5, 200] = 100000.
        for view in range(2):
            for y in range(16):
                for x in range(16):
                    # Each spatial quadrant has its own channel and view identity.
                    tokens[view, 5+y*16+x, view*16+(y//4)*4+x//4] = 2.
        return tokens

    def test_row_major_location_and_view_identity_survive_pooling(self):
        cells = spatial_vectors(self.positioned_tokens())
        expected = torch.zeros(2, 16, 384)
        for view in range(2):
            for cell in range(16):
                expected[view, cell, view*16+cell] = 1.
        torch.testing.assert_close(cells, expected, rtol=0, atol=0)

    def test_unchanged_global_block_precedes_full_then_roi_cells(self):
        tokens = self.positioned_tokens()
        vector, global_values = combine_views(tokens)
        self.assertEqual(tuple(vector.shape), (DIMENSIONS,))
        torch.testing.assert_close(global_values, pool_tokens(tokens), rtol=0, atol=0)
        torch.testing.assert_close(vector[:1536], pool_tokens(tokens).reshape(-1), rtol=0, atol=0)
        self.assertEqual(int(vector[1536:1536+384].argmax()), 0)
        self.assertEqual(int(vector[1536+6144:1536+6144+384].argmax()), 16)

    def test_prefix_poison_does_not_change_spatial_cells(self):
        tokens = self.positioned_tokens()
        expected = spatial_vectors(tokens)
        tokens[:, :5] = -987654.
        torch.testing.assert_close(spatial_vectors(tokens), expected, rtol=0, atol=0)

    def test_invalid_shapes_nonfinite_or_zero_cells_are_rejected(self):
        for tokens, prefix in [(torch.ones(2, 257, 384), 5),
                               (self.positioned_tokens(), 1),
                               (torch.full((2, 261, 384), float('nan')), 5),
                               (torch.zeros(2, 261, 384), 5)]:
            with self.assertRaises(ValueError):
                spatial_vectors(tokens, prefix)
        with self.assertRaises(ValueError):
            combine_views(self.positioned_tokens()[:1])

    def test_contract_and_per_cell_normalization_are_enforced(self):
        vector, _ = combine_views(self.positioned_tokens())
        cache = {'index': {'featurePipeline': pipeline({}), 'featureDimension': DIMENSIONS},
                 'features': vector.numpy()[None]}
        self.assertEqual(validate_spatial(cache), {})
        cache['features'] = cache['features']*2
        with self.assertRaises(ValueError):
            validate_spatial(cache)
        cache['features'] = vector.numpy()[None]
        cache['index']['featurePipeline']['preprocessing']['cellOrder'] = 'column-major'
        with self.assertRaises(ValueError):
            validate_spatial(cache)


if __name__ == '__main__':
    unittest.main()
