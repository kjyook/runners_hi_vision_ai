import unittest

import torch

from factorized_learning import branch_data, compose_log_probabilities, FactorizedHead


class FactorizedLearningTests(unittest.TestCase):
    def test_unknown_rows_do_not_enter_conditional_learning(self):
        y=torch.tensor([2,1,0,2,1])
        ix,target=branch_data(y,[0,1,2,3],'knowability')
        self.assertEqual(ix,[0,1,2,3]);self.assertEqual(target.tolist(),[0,1,1,0])
        ix,target=branch_data(y,[0,1,2,3],'conditional')
        self.assertEqual(ix,[1,2]);self.assertEqual(target.tolist(),[1,0])
        with self.assertRaisesRegex(ValueError,'both'):
            branch_data(y,[0,3],'conditional')

    def test_probability_composition_and_conditional_score(self):
        k=torch.log(torch.tensor([[.7,.3],[.2,.8]],dtype=torch.float64))
        q=torch.log(torch.tensor([[.1,.9],[.75,.25]],dtype=torch.float64))
        p=compose_log_probabilities(k,q).exp()
        torch.testing.assert_close(p,torch.tensor([[.03,.27,.7],[.6,.2,.2]],dtype=torch.float64))
        torch.testing.assert_close(p.sum(1),torch.ones(2,dtype=torch.float64))
        torch.testing.assert_close(p[:,1]/p[:,:2].sum(1),q.exp()[:,1])

    def test_finite_log_probabilities_for_extreme_logits_and_shape_guard(self):
        x=torch.tensor([[10000.,-10000.],[-10000.,10000.]])
        p=compose_log_probabilities(x,x.flip(1))
        self.assertTrue(torch.isfinite(p).all())
        torch.testing.assert_close(p.exp().sum(1),torch.ones(2))
        with self.assertRaisesRegex(ValueError,'Nx2'):
            compose_log_probabilities(torch.ones(2,3),torch.ones(2,3))

    def test_branch_parameters_are_independent_and_reload_preserves_output(self):
        model=FactorizedHead(4,0,8)
        self.assertFalse({id(p) for p in model.knowability.parameters()} & {id(p) for p in model.conditional.parameters()})
        x=torch.randn(3,4);model.knowability.normalize_from(x);model.conditional.normalize_from(x[:2])
        replica=FactorizedHead(4,0,8);replica.load_state_dict(model.state_dict())
        torch.testing.assert_close(replica(x),model(x),rtol=0,atol=0)


if __name__=='__main__':unittest.main()
