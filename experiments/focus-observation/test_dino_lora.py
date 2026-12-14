import tempfile
from pathlib import Path
import unittest

import torch
from torch.nn import functional as F

import dino_lora as lora
import dino_spatial as spatial
from train import Head


class LastProjectionTests(unittest.TestCase):
    def setUp(self):
        torch.set_num_threads(1)
        torch.manual_seed(302)
        self.base = torch.randn(2, 2, 261, 384)
        self.activation = torch.randn(2, 2, 261, 1536)
        self.params = {'norm_weight': torch.randn(384), 'norm_bias': torch.randn(384),
                       'norm_eps': 1e-6, 'gamma': torch.rand(384)}
        self.model = lora.LastProjection(Head(spatial.DIMENSIONS, 64), **self.params)

    def test_zero_update_reproduces_existing_spatial_pooling(self):
        tokens = F.layer_norm(self.base, (384,), self.params['norm_weight'], self.params['norm_bias'], 1e-6)
        expected = torch.stack([spatial.combine_views(t)[0] for t in tokens])
        torch.testing.assert_close(self.model.vectors(self.base, self.activation), expected, rtol=0, atol=1e-7)

    def test_update_is_equivalent_to_merged_final_projection(self):
        # Includes LayerScale, final norm, and full/ROI spatial pooling.
        self.model.up.weight.data.normal_(std=.01)
        delta = F.linear(self.activation, self.model.up.weight @ self.model.down.weight)
        tokens = F.layer_norm(self.base + self.params['gamma'] * delta, (384,),
                              self.params['norm_weight'], self.params['norm_bias'], 1e-6)
        torch.testing.assert_close(self.model.vectors(self.base, self.activation), lora.batch_vectors(tokens), atol=1e-7, rtol=1e-5)

    def test_batches_do_not_mix_photos_or_views(self):
        joined = self.model(self.base, self.activation)
        singles = torch.cat([self.model(self.base[i:i+1], self.activation[i:i+1]) for i in range(2)])
        torch.testing.assert_close(joined, singles, atol=1e-6, rtol=1e-5)

    def test_only_adapter_and_head_can_receive_gradients(self):
        params_before = {k: v.clone() for k, v in self.model.named_buffers()}
        loss = F.cross_entropy(self.model(self.base, self.activation), torch.tensor([0, 2]))
        loss.backward()
        self.assertGreater(float(self.model.up.weight.grad.abs().sum()), 0)
        self.assertEqual(float(self.model.down.weight.grad.abs().sum()), 0)
        self.assertIsNone(self.base.grad)
        self.assertIsNone(self.activation.grad)
        for k, v in self.model.named_buffers():
            self.assertIsNone(v.grad)
            self.assertTrue(torch.equal(v, params_before[k]))

    def test_checkpoint_reproduces_output_and_rejects_other_kind(self):
        with tempfile.TemporaryDirectory() as td:
            path = Path(td)/'model.pt'
            lora.save_model(path, self.model, ['train-1'], ['selection-1'])
            restored = lora.load_model(path)
            self.assertTrue(torch.equal(self.model(self.base, self.activation), restored(self.base, self.activation)))
            info = torch.load(path, weights_only=True); info['kind'] = 'other'; torch.save(info, path)
            with self.assertRaises(ValueError): lora.load_model(path)

    def test_rejects_missing_view_and_misaligned_activation(self):
        with self.assertRaises(ValueError): self.model(self.base[:, :1], self.activation[:, :1])
        with self.assertRaises(ValueError): self.model(self.base, self.activation[:, :, :-1])

    def test_rejects_fit_selection_overlap_before_training(self):
        with self.assertRaises(ValueError):
            lora.fit(None, None, None, None, None, [0, 1], [1, 2], 1)


if __name__ == '__main__':
    unittest.main()
