import unittest
from common import *
from model import FrozenV14,FeatureHead,Comparison
from selection import choose
from pipeline import masked_loss
def sample(label='yes',visible=True):return {'cohort':'v15-validation','labels':dict.fromkeys(AXES,label),'observable':dict.fromkeys(AXES,visible)}
def candidates(v,r):return {'shared-e10':{'kind':'shared','epoch':10,'validation':v,'replay':r}}
class Contracts(unittest.TestCase):
 def test_frozen_v14_parity_two_passes_and_extra_features(self):
  torch.set_num_threads(4);model=Comparison().eval();torch.manual_seed(7);x=torch.randn(1,3,224,224);y=torch.randn_like(x);calls=[]
  encoder=model.prior.prior.prior.prior.prior.previous.base.baseline.encoder
  hook=encoder.blocks.register_forward_hook(lambda *args:calls.append(1))
  with torch.no_grad():features,p=model.prior.feature_outputs(x,y)
  hook.remove();self.assertEqual(len(calls),2);self.assertEqual(tuple(features.shape),(1,7680));self.assertEqual(tuple(p.shape),(1,66))
  q=core.session(policies()[0]['onnx']['path']).run(['logits'],{'images':x.numpy(),'details':y.numpy()})[0]
  self.assertTrue(np.allclose(p.numpy(),q,atol=.001,rtol=.001));self.assertTrue(all(not a.requires_grad for a in model.prior.parameters()))
  before={k:v.clone() for k,v in model.prior.state_dict().items()};opt=torch.optim.SGD(model.phone.parameters(),lr=.01);model.phone(features.detach()).sum().backward();opt.step();self.assertTrue(all(torch.equal(v,model.prior.state_dict()[k]) for k,v in before.items()))
 def test_cached_gate_and_reading_match_v14(self):
  rows=read(V14/'evaluation/result.json')['rows'];ps=policies();p=np.array([r['logits'] for r in rows],np.float32);g=gate_scores(p,*ps[:5]);z=reading_scores(p,ps[3],ps[4])
  for i,r in enumerate(rows):
   for j,a in enumerate(AXES):self.assertEqual(bool(g[i,j]>=0),r['predictions']['v14-visibility-gate'][a]!='unknown')
   self.assertEqual(bool(z[i]>=0),r['predictions']['v12-replay']['reading_or_writing']=='yes')
 def test_shared_ignores_new_spatial_features(self):
  x=torch.randn(2,7680);y=x.clone();y[:,5120:]+=10;shared=FeatureHead(5120);spatial=FeatureHead(7680)
  self.assertTrue(torch.equal(shared(x),shared(y)));self.assertFalse(torch.equal(spatial(x),spatial(y)))
 def test_phone_repair_cannot_sacrifice_known_behavior(self):
  ss=[sample(),sample('unknown',False)];raw=np.ones((4,5),np.float32);gate=np.ones((4,5),np.float32)*2
  c={'phone':candidates([2,-2],[2,-2]),'reading':candidates([0,0],[0,0])};s=choose(c,raw,gate,ss,ss)
  self.assertEqual(s['phone']['errors']['replay'],0);self.assertEqual(s['phone']['protectedBehaviorLost'],0)
  c['phone']=candidates([-100,-2],[-100,-2]);s=choose(c,raw,gate,ss,ss);self.assertEqual(s['phone']['candidate'],'old')
 def test_reading_residual_fixes_error_without_losing_correct(self):
  ss=[sample(),sample('no')];raw=np.ones((4,5),np.float32);raw[:,3]=[-2,-2,-2,-2];gate=np.ones((4,5),np.float32)*2
  c={'phone':{},'reading':candidates([8,0],[8,0])};s=choose(c,raw,gate,ss,ss);self.assertEqual(s['reading']['errors']['replay'],0);self.assertGreater(s['reading']['alpha'],0)
  c['reading']=candidates([8,100],[8,100]);s=choose(c,raw,gate,ss,ss);self.assertEqual(s['reading']['candidate'],'old')
 def test_reading_cannot_release_an_existing_hold(self):
  p=np.ones(68,np.float32)*2;ps=policies();p[44]=p[51]=p[63]=p[65]=-100;p[67]=100
  s={'phone':{'mode':'old','threshold':.5},'reading':{'alpha':4}}
  r=decisions(p,s,*ps);self.assertEqual(r['v14-visibility-gate']['reading_or_writing'],'unknown');self.assertEqual(r['v15-spatial-repair']['reading_or_writing'],'unknown')
 def test_zero_residual_preserves_previous_behavior(self):
  ps=policies();p=np.arange(68,dtype=np.float32)/10-2;s={'phone':{'mode':'old','threshold':.5},'reading':{'alpha':0}}
  r=decisions(p,s,*ps);self.assertEqual(r['v14-visibility-gate'],r['v15-spatial-repair'])
 def test_unknown_labels_do_not_train(self):
  p=torch.tensor([[2.],[0.]],requires_grad=True);loss=masked_loss(p,torch.zeros_like(p),torch.tensor([[True],[False]]));loss.backward();self.assertEqual(float(p.grad[1]),0)
 def test_bad_inputs_fail(self):
  for p in (np.zeros(67),np.full(68,np.nan)):
   with self.assertRaises(ValueError):decisions(p,{},{},{},{},{},{},{})
 def test_independent_decision_arithmetic_on_cached_photos(self):
  import audit
  ps=policies();s={'phone':{'mode':'and','threshold':.025},'reading':{'alpha':.1}}
  for row in read(V14/'evaluation/result.json')['rows']:
   p=np.asarray(row['logits']+[3.14,-2.72],np.float32)
   self.assertEqual(decisions(p,s,*ps),audit.decide(p.tolist(),s,*ps))
  self.assertTrue(callable(audit.prior.prior.prior.prior.counter.recount))
if __name__=='__main__':unittest.main()
