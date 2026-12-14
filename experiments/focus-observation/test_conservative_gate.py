import unittest

import numpy as np

from conservative_gate import select_gate
from train import metrics


class ConservativeGateTests(unittest.TestCase):
    def test_small_perfect_calibration_does_not_masquerade_as_strong_evidence(self):
        y=np.repeat([0,1,2],10);p=np.eye(3)[y]
        threshold,result=select_gate(p,y,[f'g{i%4}' for i in range(len(y))])
        self.assertEqual(threshold,1.01)
        self.assertEqual(result['reason'],'lower_limits_not_met')

    def test_enough_perfect_examples_can_pass_without_changing_probabilities(self):
        y=np.repeat([0,1,2],100);p=np.eye(3)[y]*.98+.02/3;original=p.copy()
        threshold,result=select_gate(p,y,[f'g{i%5}' for i in range(len(y))])
        self.assertEqual(threshold,0.)
        self.assertEqual(metrics(p,y,threshold)['coverageOnKnown'],1.)
        np.testing.assert_array_equal(p,original)
        self.assertEqual(result['reason'],'calibration_lower_limit_gate')

    def test_groups_and_invalid_probabilities_are_checked(self):
        y=np.repeat([0,1,2],100);p=np.eye(3)[y]
        threshold,result=select_gate(p,y,['g']*len(y))
        self.assertEqual(threshold,1.01);self.assertEqual(result['reason'],'insufficient_calibration_support')
        with self.assertRaisesRegex(ValueError,'Invalid'):
            select_gate(p*2,y,['g']*len(y))

    def test_permutation_invariance(self):
        y=np.repeat([0,1,2],100);p=np.eye(3)[y]*.98+.02/3;groups=np.array([f'g{i%5}'for i in range(len(y))])
        rng=np.random.default_rng(7);ix=rng.permutation(len(y))
        self.assertEqual(select_gate(p,y,groups)[0],select_gate(p[ix],y[ix],groups[ix])[0])


if __name__=='__main__':unittest.main()
