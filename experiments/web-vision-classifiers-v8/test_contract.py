import unittest
import torch
from torch import nn
from common import AXES,predictions,summarize,v7_features
from pipeline import Combined,masked_balanced,choose_gate

class Contracts(unittest.TestCase):
    def test_unknown_truth_has_zero_training_gradient(self):
        x=torch.zeros((2,5),requires_grad=True);y=torch.ones((2,5));mask=torch.ones((2,5),dtype=torch.bool)
        mask[0,2]=False;masked_balanced(x,y,mask).backward()
        self.assertEqual(x.grad[0,2].item(),0);self.assertNotEqual(x.grad[1,2].item(),0)

    def test_target_uncertainty_abstains_for_every_action(self):
        got=predictions([100]*5,[-100,100,100,100,100],dict.fromkeys(AXES,.5))
        self.assertEqual(got,dict.fromkeys(AXES,'unknown'))
        got=predictions([100]*5,[100,100,-100,100,100],dict.fromkeys(AXES,.5))
        self.assertEqual(got['phone_interaction'],'unknown');self.assertEqual(got['head_down'],'yes')

    def test_abstention_does_not_count_as_correct_or_negative(self):
        def row(truth,pred,visible):
            return {'labels':dict.fromkeys(AXES,truth),'predictions':{'x':dict.fromkeys(AXES,pred)},'observableForVariant':{'x':dict.fromkeys(AXES,visible)}}
        rows=[row('yes','yes',True),row('yes','unknown',True),row('no','yes',True),row('unknown','unknown',False),row('unknown','no',False)]
        m=summarize(rows,'x')['head_down']
        self.assertEqual((m['known'],m['correct'],m['incorrect'],m['abstained']),(3,1,1,1))
        self.assertEqual((m['unobservableTotal'],m['unobservableRejected'],m['unobservableAccepted']),(2,1,1))
        self.assertEqual(m['positiveAbstained'],1)

    def test_candidate_training_preserves_original_model(self):
        baseline=nn.Module();baseline.encoder=nn.Linear(7,1280);baseline.head=nn.Sequential(nn.Linear(1280,128),nn.ReLU(),nn.Linear(128,4))
        baseline.register_buffer('feature_mean',torch.zeros(1280));baseline.register_buffer('feature_scale',torch.ones(1280))
        base=nn.Module();base.baseline=baseline;base.desk=nn.Linear(128,1);base.requires_grad_(False)
        x=torch.randn(3,7);z,old=v7_features(base,x);model=Combined(base)
        before={k:v.clone() for k,v in base.state_dict().items()}
        self.assertTrue(torch.equal(model(x)[:,:5],old))
        opt=torch.optim.SGD(model.head.parameters(),lr=.01);model.head(z).sum().backward();opt.step()
        self.assertTrue(all(torch.equal(v,base.state_dict()[k]) for k,v in before.items()))
        self.assertTrue(torch.equal(model(x)[:,:5],old))
        self.assertFalse(torch.equal(model(x)[:,5:10],old))

    def test_gate_selection_reports_unmet_rejection_target(self):
        scores=__import__('numpy').full((4,5),.99);labels=torch.tensor([[1]*5,[1]*5,[0]*5,[0]*5])
        choices=choose_gate(scores,labels)
        self.assertFalse(choices['head_down']['rejectGoalMet'])
        self.assertEqual(choices['head_down']['threshold'],.5)

if __name__=='__main__':unittest.main()
