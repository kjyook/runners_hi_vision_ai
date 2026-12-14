import tempfile
import unittest
from pathlib import Path

import numpy as np
import torch
from torch import nn

from train import FiveAxis, balanced_loss, choose_threshold, metrics, verify_samples


class Contracts(unittest.TestCase):
    def test_fifth_output_updates_without_old_path_change(self):
        torch.manual_seed(1)
        base=nn.Module();base.encoder=nn.Identity();base.head=nn.Sequential(nn.Linear(1280,128),nn.ReLU(),nn.Linear(128,4))
        base.register_buffer('feature_mean',torch.zeros(1280));base.register_buffer('feature_scale',torch.ones(1280))
        base.requires_grad_(False).eval()
        x=torch.randn(8,1280);expected=base.head(x).detach().clone()
        saved={k:v.clone() for k,v in base.state_dict().items()}
        for kind in ('hidden128','backbone1280'):
            model=FiveAxis(base,kind)
            opt=torch.optim.AdamW(model.desk.parameters(),lr=.01)
            start=model.desk.weight.detach().clone()
            loss=balanced_loss(model(x)[:,4:],torch.tensor([[1.],[0.]]*4));loss.backward();opt.step()
            self.assertFalse(torch.equal(start,model.desk.weight))
            self.assertTrue(torch.equal(expected,model(x)[:,:4]))
            self.assertTrue(all(torch.equal(v,base.state_dict()[k]) for k,v in saved.items()))
            self.assertEqual(tuple(model(x).shape),(8,5))

    def test_unknown_not_counted_as_negative(self):
        m=metrics(['yes','no','unknown'],[.9,.1,.99],.5)
        self.assertEqual((m['known'],m['unknown'],m['correct'],m['fp']),(2,1,2,0))

    def test_metrics_include_misses_and_false_positives(self):
        m=metrics(['yes','yes','no','no'],[.9,.1,.8,.2],.5)
        self.assertEqual((m['tp'],m['tn'],m['fp'],m['fn']),(1,1,1,1))
        self.assertEqual(m['balancedAccuracy'],.5)

    def test_threshold_ties_prefer_half(self):
        self.assertEqual(choose_threshold(['yes','no'],[.95,.05])['threshold'],.5)

    def test_loss_requires_both_classes(self):
        with self.assertRaises(ValueError):balanced_loss(torch.ones(3,1),torch.ones(3,1))

    def test_normalization_folding(self):
        torch.manual_seed(2);x=torch.randn(4,128);mean=torch.randn(128);scale=torch.rand(128)+.1
        head=nn.Linear(128,1)
        expected=head((x-mean)/scale)
        actual=x@(head.weight/scale).T+head.bias-(head.weight*mean/scale).sum(1)
        self.assertTrue(torch.allclose(expected,actual,atol=1e-5,rtol=1e-5))

    def test_incomplete_labels_rejected(self):
        from train import sha
        with tempfile.TemporaryDirectory() as root:
            path=Path(root)/'sample';path.write_bytes(b'fixture')
            with self.assertRaises(ValueError):verify_samples([{'sampleId':'1','sha256':sha(path),'path':str(path),'groupId':'g','split':'train','labels':{'desk_resting':'yes'}}])


if __name__=='__main__':unittest.main()
