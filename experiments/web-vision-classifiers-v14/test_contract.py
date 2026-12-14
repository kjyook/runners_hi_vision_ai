import unittest
from common import *
from model import Comparison,RegionalVisibility
from pipeline import masked_loss
from selection import choose
def sample(label='yes',visible=True):return {'cohort':'v14-validation','labels':dict.fromkeys(AXES,label),'observable':dict.fromkeys(AXES,visible)}
class Contracts(unittest.TestCase):
 def test_cached_v13_gate_scores_match_original_decisions(self):
  rows=read(V13/'evaluation/result.json')['rows'];policies=[read(v/'training/run1/selection.json') for v in (V13,V12,V11,V10)]
  scores=gate_scores(np.array([r['logits'] for r in rows],np.float32),*policies)
  for i,r in enumerate(rows):
   for j in GATE_AXES:self.assertEqual(bool(scores[i,j]>=0),r['predictions']['v13-visibility-gate'][AXES[j]]!='unknown')
 def test_frozen_v13_parity_and_training_isolation(self):
  torch.set_num_threads(4);model=Comparison().eval();torch.manual_seed(7);f=torch.randn(1,3,224,224);r=torch.randn_like(f)
  with torch.no_grad():x,old=model.prior.feature_outputs(f,r);out=model(f,r)
  self.assertEqual(tuple(out.shape),(1,66));self.assertTrue(torch.equal(old,out[:,:62]));self.assertTrue(all(not p.requires_grad for p in model.prior.parameters()))
  s=read(V13/'training/run1/selection.json');q=core.session(s['onnx']['path']).run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0];self.assertTrue(np.allclose(old.numpy(),q,atol=.001,rtol=.001))
  before={k:v.clone() for k,v in model.prior.state_dict().items()};optimizer=torch.optim.SGD(model.shared.parameters(),lr=.01);model.shared(x.detach()).sum().backward();optimizer.step();self.assertTrue(all(torch.equal(v,model.prior.state_dict()[k]) for k,v in before.items()))
 def test_regional_reading_does_not_depend_on_bottom_or_roi(self):
  h=RegionalVisibility().eval();x=torch.randn(3,5120);other=x.clone();other[:,1280:2560]+=100;other[:,3840:]+=100
  self.assertTrue(torch.equal(h(x)[:,1],h(other)[:,1]));self.assertFalse(torch.equal(h(x)[:,:1],h(other)[:,:1]))
 def test_gate_releases_wrong_hold_and_rejects_hidden(self):
  ss=[sample(),sample('unknown',False)];old=np.array([[-4]*5,[4]*5],np.float32);c={'shared':{'validation':[[4]*2,[-4]*2],'replay':[[4]*2,[-4]*2]}};r=choose(c,old,old,np.ones((2,5),bool),np.ones((2,5),bool),ss,ss)
  self.assertTrue(all(v['errors']['replay']==0 and v['protectedVisibilityLost']==0 for v in r.values()))
 def test_gate_cannot_trade_away_old_correct(self):
  ss=[sample(),sample('unknown',False)];old=np.array([[4]*5,[-4]*5],np.float32);c={'shared':{'validation':[[-100]*2,[100]*2],'replay':[[-100]*2,[100]*2]}};r=choose(c,old,old,np.ones((2,5),bool),np.ones((2,5),bool),ss,ss)
  self.assertTrue(all(v['candidate']=='old' and v['newKnownAbstained']==0 for v in r.values()))
 def test_unlabeled_visibility_cannot_hide_known_behavior(self):
  ss=[sample()];ss[0]['observable']=dict.fromkeys(AXES,None);ss.append(sample('unknown',False));old=np.array([[4]*5,[-4]*5],np.float32);c={'shared':{'validation':[[-100]*2,[-100]*2],'replay':[[-100]*2,[-100]*2]}};r=choose(c,old,old,np.ones((2,5),bool),np.ones((2,5),bool),ss,ss)
  self.assertTrue(all(v['newKnownAbstained']==0 for v in r.values()))
 def test_masked_unknown_gradient_and_error_weight(self):
  p=torch.tensor([[2.],[0.],[0.]],requires_grad=True);y=torch.zeros((3,1));m=torch.tensor([[True],[True],[False]]);w=torch.tensor([[8.],[1.],[999.]])
  loss=masked_loss(p,y,m,w);loss.backward();self.assertEqual(float(p.grad[2,0]),0);self.assertGreater(float(p.grad[0,0]),float(p.grad[1,0]))
 def test_old_policy_identity_and_axis_independence(self):
  p13=read(V13/'training/run1/selection.json');p12=read(V12/'training/run1/selection.json');p11=read(V11/'training/run1/selection.json');p10=read(V10/'training/run1/selection.json');p9=read(V9/'training/run1/selection.json');p=np.arange(66,dtype=np.float32)/10-2
  s={'gate':{AXES[j]:{'candidate':'old','mode':'old','threshold':.5} for j in GATE_AXES}};r=decisions(p,s,p13,p12,p11,p10,p9);self.assertEqual(r['v13-visibility-gate'],r['v14-visibility-gate'])
  s['gate']['phone_interaction']={'candidate':'regional','mode':'new','threshold':.5};p[64]=-100;r=decisions(p,s,p13,p12,p11,p10,p9)
  for a in ('person_visible','head_down','reading_or_writing','desk_resting'):self.assertEqual(r['v13-visibility-gate'][a],r['v14-visibility-gate'][a])
 def test_invalid_outputs(self):
  with self.assertRaises(ValueError):decisions(np.zeros(65),{},{},{},{},{},{})
  with self.assertRaises(ValueError):decisions(np.full(66,np.nan),{},{},{},{},{},{})
if __name__=='__main__':unittest.main()
