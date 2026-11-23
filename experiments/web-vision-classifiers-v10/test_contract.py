import unittest
from types import SimpleNamespace
import torch
from torch import nn
import numpy as np
from common import AXES
from pipeline import Reader,masked_loss,decisions
from selection import protected_losses,reading_prediction,select_reader,select_gate

def sample(cohort,truth='yes',visible=True):
 return {'cohort':cohort,'labels':dict.fromkeys(AXES,truth),'observable':dict.fromkeys(AXES,visible)}

class Contract(unittest.TestCase):
 def test_equal_accuracy_cannot_trade_away_a_previous_correct_prediction(self):
  self.assertEqual(protected_losses(np.array([False,True]),np.array([1.,-1.]),np.array([1.,1.]),np.ones(2,dtype=bool)),1)
 def test_disabled_corrections_preserve_original_even_extreme_new_logits(self):
  original=np.array([-1.,1.,0.]);new=np.array([1000.,-1000.,-1000.])
  np.testing.assert_array_equal(reading_prediction(original,new,0,1),original>=0)
 def test_selection_rejects_new_reading_gain_that_breaks_old_correct_negative(self):
  valid=[sample('legacy-validation','no'),sample('v10-validation','yes')]
  compat=[sample('prior-v4-test','no'),sample('previous-v9-64','yes')]
  original=np.full((2,5),-1.)
  candidates=[{'name':'unsafe','lambda':1.,'validationLogits':[-10,10],'compatibilityLogits':[10,10],'validationBCE':.01},
              {'name':'safe','lambda':1.,'validationLogits':[-10,10],'compatibilityLogits':[-10,10],'validationBCE':.02}]
  result=select_reader(candidates,original,original,valid,compat)
  self.assertEqual(result['candidate'],'safe');self.assertEqual(result['protectedCorrectLost'],0)
  self.assertTrue(any(not c['eligible'] for c in result['choices']))
 def test_uncertain_person_does_not_erase_other_axes(self):
  selection={'reader':{'low':0,'high':1},'behaviorAlpha':{a:0 for a in AXES if a!='reading_or_writing'},'gateThresholds':dict.fromkeys(AXES,.1)}
  p=np.ones(46);p[41]=-100
  result=decisions(p,selection,dict.fromkeys(AXES,.1),dict.fromkeys(AXES,.1))['v10-dual-gate']
  self.assertEqual(result['person_visible'],'unknown');self.assertTrue(all(result[a]=='yes' for a in AXES[1:]))
  p[41:]=-100;self.assertEqual(set(decisions(p,selection,dict.fromkeys(AXES,.1),dict.fromkeys(AXES,.1))['v10-dual-gate'].values()),{'unknown'})
 def test_reader_starts_at_original_and_cannot_update_original_weights(self):
  baseline=nn.Sequential(nn.Linear(1280,128),nn.ReLU(),nn.Linear(128,4)).requires_grad_(False)
  base=SimpleNamespace(baseline=SimpleNamespace(head=baseline));snapshot={k:v.clone() for k,v in baseline.state_dict().items()}
  reader=Reader(base);x=torch.randn(3,2560)
  self.assertTrue(torch.allclose(reader(x),baseline(x[:,:1280])[:,3:4],atol=1e-6))
  torch.optim.SGD(reader.parameters(),lr=.01).zero_grad();reader(x).sum().backward()
  with torch.no_grad():
   for p in reader.parameters():p.add_(-.01*p.grad)
  self.assertTrue(all(torch.equal(v,baseline.state_dict()[k]) for k,v in snapshot.items()))
 def test_unknown_truth_has_no_gradient(self):
  p=torch.zeros((2,1),requires_grad=True);loss=masked_loss(p,torch.tensor([[1.],[0.]]),torch.tensor([[True],[False]]));loss.backward()
  self.assertEqual(float(p.grad[1,0]),0.)
 def test_unmet_visibility_targets_are_not_reported_as_passed(self):
  valid=[sample('v10-validation','yes',True),sample('v10-validation','unknown',False)]
  compat=[sample('prior-v4-test','yes',None),sample('previous-v9-64','yes',True),sample('previous-v9-64','unknown',False)]
  result=select_gate(np.full((2,5),8.),np.full((3,5),8.),valid,compat)
  self.assertTrue(all(not c['goalMet'] for c in result.values()));self.assertTrue(all(c['validationRejectRate']==0 for c in result.values()))
 def test_nonfinite_reading_output_is_rejected(self):
  with self.assertRaises(ValueError):reading_prediction(np.array([1]),np.array([np.nan]),0,1)

if __name__=='__main__':
 torch.set_num_threads(2);unittest.main()
