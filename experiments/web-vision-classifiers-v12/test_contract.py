import unittest
from common import *
from model import Comparison,SpatialHead
from pipeline import masked_loss
from selection import choose_desk,choose_gate,lost
def sample(value='yes',visible=True):return {'cohort':'v12-validation','labels':dict.fromkeys(AXES,value),'observable':dict.fromkeys(AXES,visible)}
class Contracts(unittest.TestCase):
 def test_per_item_preservation(self):
  self.assertEqual(lost(np.array([False,True]),np.array([True,False]),np.array([1,1]),np.array([True,True])),1)
 def test_desk_fallback_when_gain_loses_existing_correct(self):
  ss=[sample(),sample('no')];b=np.ones((2,5),np.float32);c=[{'name':'x','lambda':.1,'validationDelta':[[-4],[-4]],'replayDelta':[[-4],[-4]]}];r=choose_desk(c,b,b,ss,ss)
  self.assertEqual(r['protectedCorrectLost'],0);self.assertLessEqual(r['alpha'],.25)
 def test_gate_repairs_hidden_without_forcing_other_axes(self):
  ss=[sample(),sample('unknown',False)];old=np.ones((2,5),np.float32)*4;new=np.array([[4,4],[-4,-4]],np.float32);r=choose_gate(new,new,old,old,ss,ss)
  self.assertEqual(set(r),{'phone_interaction','desk_resting'});self.assertTrue(all(c['errors']['replay']==0 and c['protectedVisibilityLost']==0 for c in r.values()))
 def test_gate_fallback_for_new_false_reject(self):
  ss=[sample(),sample('unknown',False)];old=np.array([[4]*5,[-4]*5],np.float32);new=np.full((2,2),-100,np.float32);r=choose_gate(new,new,old,old,ss,ss)
  self.assertTrue(all(c['mode']=='old' for c in r.values()))
 def test_masked_unknown_gradient_and_hard_weight(self):
  p=torch.tensor([[2.],[0.],[0.]],requires_grad=True);y=torch.zeros((3,1));m=torch.tensor([[True],[True],[False]]);w=torch.tensor([[8.],[1.],[999.]])
  loss=masked_loss(p,y,m,w);expected=(8*torch.nn.functional.softplus(p[0,0])+torch.nn.functional.softplus(p[1,0]))/9
  self.assertTrue(torch.allclose(loss,expected));loss.backward();self.assertEqual(float(p.grad[2,0]),0);self.assertGreater(float(p.grad[0,0]),float(p.grad[1,0]))
 def test_zero_residual_and_frozen_v11_parity(self):
  torch.set_num_threads(4);model=Comparison().eval();torch.manual_seed(7);f=torch.randn(1,3,224,224);r=torch.randn_like(f)
  with torch.no_grad():x,old=model.prior.feature_outputs(f,r);out=model(f,r)
  self.assertEqual(tuple(x.shape),(1,5120));self.assertEqual(tuple(out.shape),(1,56));self.assertEqual(float(out[0,53]),0)
  s=read(V11/'training/run1/selection.json');q=core.session(s['onnx']['path']).run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0]
  self.assertTrue(np.allclose(old.numpy(),q,atol=.001,rtol=.001));self.assertTrue(all(not p.requires_grad for p in model.prior.parameters()))
  prior={k:v.clone() for k,v in model.prior.state_dict().items()};optimizer=torch.optim.SGD(model.desk.parameters(),lr=.01);model.desk(x.detach()).sum().backward();optimizer.step();self.assertTrue(all(torch.equal(v,model.prior.state_dict()[k]) for k,v in prior.items()))
 def test_baseline_identity_and_restricted_policy_changes(self):
  p11=read(V11/'training/run1/selection.json');p10=read(V10/'training/run1/selection.json');p9=read(V9/'training/run1/selection.json');p=np.arange(56,dtype=np.float32)/10-2
  s={'desk':{'alpha':0},'gate':{a:{'mode':'old','threshold':.5} for a in ('phone_interaction','desk_resting')}};r=decisions(p,s,p11,p10,p9)
  self.assertEqual(r['v11-spatial-gate'],r['v12-replay-gate']);s['desk']['alpha']=1;s['gate']['phone_interaction']={'mode':'new','threshold':.5};p[53]=-100;p[54]=-100;r=decisions(p,s,p11,p10,p9)
  for a in ('person_visible','head_down','reading_or_writing'):self.assertEqual(r['v11-spatial-gate'][a],r['v12-replay-gate'][a])
 def test_invalid_outputs_fail(self):
  with self.assertRaises(ValueError):decisions(np.zeros(55),{},{},{},{})
  with self.assertRaises(ValueError):decisions(np.full(56,np.nan),{},{},{},{})
if __name__=='__main__':unittest.main()
