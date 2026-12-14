import unittest

import torch

from auxiliary import FIELDS
from multitask import MultitaskHead, auxiliary_loss


class MultitaskTests(unittest.TestCase):
    def test_unannotated_rows_do_not_become_unknown_training_targets(self):
        logits = {'gaze': torch.tensor([[1., 2.], [3., -1.]], requires_grad=True)}
        loss = auxiliary_loss(logits, {'gaze': torch.tensor([-1, 0])})
        loss.backward()
        self.assertTrue(torch.equal(logits['gaze'].grad[0], torch.zeros(2)))
        self.assertGreater(float(logits['gaze'].grad[1].abs().sum()), 0)
        empty = auxiliary_loss(logits, {'gaze': torch.tensor([-1, -1])})
        self.assertEqual(float(empty.detach()), 0.)

    def test_direction_features_abstain_when_predicted_visibility_is_missing(self):
        model = MultitaskHead(5)
        with torch.no_grad():
            for head in model.fields:
                head.weight.zero_(); head.bias.zero_()
            model.fields[0].bias[2] = 10.  # eyes out of frame
            model.fields[1].bias[0] = 10.  # face visible
        x = torch.ones(2, 5)
        study, _, p = model.outputs(x)
        self.assertTrue(torch.equal(p['gaze'][:, -1], torch.ones(2)))
        self.assertTrue(torch.equal(p['gaze'][:, :-1], torch.zeros(2, 5)))
        self.assertEqual(tuple(study.shape), (2, 3))
        with torch.no_grad():
            model.fields[1].bias.zero_(); model.fields[1].bias[2] = 10.
        _, _, p = model.outputs(x)
        for field in ('head.yaw', 'head.pitch', 'gaze'):
            self.assertTrue(torch.equal(p[field][:, -1], torch.ones(2)))

    def test_auxiliary_loss_updates_only_new_model_and_missing_fields_are_excluded(self):
        model = MultitaskHead(5); x = torch.randn(4, 5)
        study, logits, _ = model.outputs(x)
        labels = {f: torch.full((4,), -1, dtype=torch.long) for f in FIELDS}
        labels['visibility.eyes'][0] = 0
        auxiliary_loss(logits, labels).backward()
        self.assertIsNotNone(model.shared[0].weight.grad)
        self.assertIsNone(model.study.weight.grad)
        self.assertIsNone(model.fields[1].weight.grad)
        self.assertIsNotNone(model.fields[0].weight.grad)


if __name__ == '__main__':
    unittest.main()
