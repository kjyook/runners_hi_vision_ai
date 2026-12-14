import copy,unittest
from common import *
from model import Comparison,SpatialHead
from pipeline import masked_loss
from selection import choose_behavior,choose_gate,lost

def sample(cohort='v11-validation',value='yes',visible=True):
 return {'cohort':cohort,'labels':dict.fromkeys(AXES,value),'observable':dict.fromkeys(AXES,visible)}

class Contracts(unittest.TestCase):
 def test_protection_is_per_sample_not_aggregate(self):
  self.assertEqual(lost(np.array([False,True]),np.array([1,-1]),np.array([1,1]),np.array([True,True])),1)
 def test_behavior_falls_back_if_gain_costs_existing_correct(self):
  samples=[sample(),sample(value='no')];base=np.ones((2,5),dtype=np.float32)
  candidates=[{'name':'x','lambda':.05,'validationDelta':[[-4,-4],[-4,-4]],'compatibilityDelta':[[-4,-4],[-4,-4]]}]
  chosen=choose_behavior(candidates,base,base,samples,samples)
  for c in chosen.values():self.assertEqual(c['protectedCorrectLost'],0);self.assertLessEqual(c['alpha'],.25)
 def test_gate_and_can_fix_miss_without_losing_old_correct(self):
  samples=[sample(),sample(value='unknown',visible=False)];old=np.ones((2,5),dtype=np.float32)*4;new=old.copy();new[1]=-4
  result=choose_gate(new,new,old,old,samples,samples,{'gateThresholds':dict.fromkeys(AXES,.5)})
  for c in result.values():self.assertEqual(c['errors']['compatibility'],0);self.assertEqual(c['protectedVisibilityLost'],0)
 def test_old_gate_fallback_when_new_loses_visible_correct(self):
  samples=[sample(),sample(value='unknown',visible=False)];old=np.array([[4]*5,[-4]*5],dtype=np.float32);new=np.full((2,5),-100,dtype=np.float32)
  result=choose_gate(new,new,old,old,samples,samples,{'gateThresholds':dict.fromkeys(AXES,.5)})
  self.assertTrue(all(c['mode']=='old' for c in result.values()))
 def test_unknown_labels_have_no_gradient(self):
  p=torch.zeros((2,2),requires_grad=True);y=torch.ones((2,2));m=torch.tensor([[True,False],[False,True]])
  masked_loss(p,y,m).backward();self.assertEqual(p.grad[0,1],0);self.assertEqual(p.grad[1,0],0)
 def test_zero_initialized_residual_is_exactly_zero(self):
  head=SpatialHead(2,True);self.assertTrue(torch.equal(head(torch.randn(3,5120)),torch.zeros(3,2)))
 def test_spatial_extraction_preserves_frozen_v10_path(self):
  torch.set_num_threads(4);model=Comparison().eval();base=model.prior.previous.base;p10=read(V10/'training/run1/selection.json')
  ref=core.session(p10['onnx']['path']);torch.manual_seed(123);f=torch.randn(1,3,224,224);r=torch.randn_like(f)
  with torch.no_grad():x,p=model.prior.feature_outputs(f,r);out=model(f,r)
  self.assertEqual(tuple(x.shape),(1,5120));self.assertEqual(tuple(out.shape),(1,53));self.assertTrue(torch.equal(out[:,46:48],torch.zeros(1,2)))
  q=ref.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0]
  self.assertTrue(np.allclose(p.numpy(),q,atol=.001,rtol=.001));self.assertTrue(all(not v.requires_grad for v in model.prior.parameters()))
  before={k:v.clone() for k,v in model.prior.state_dict().items()};head=model.reader;optimizer=torch.optim.SGD(head.parameters(),lr=.01);head(x.detach()).sum().backward();optimizer.step()
  self.assertTrue(all(torch.equal(v,model.prior.state_dict()[k]) for k,v in before.items()))
 def test_invalid_output_rejected(self):
  with self.assertRaises(ValueError):decisions(np.zeros(52),{}, {},{})
  with self.assertRaises(ValueError):accept(np.array([float('nan')]),.5)

if __name__=='__main__':unittest.main()
