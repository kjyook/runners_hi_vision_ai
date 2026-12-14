"""Offline shared primitives; immutable v10 evidence remains in its directory."""
import importlib.util
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('v11_previous_common',ROOT/'experiments/web-vision-classifiers-v10/common.py')
previous=importlib.util.module_from_spec(spec);spec.loader.exec_module(previous)
for name in ('hashlib','json','math','np','torch','nn','AXES','core','old','load_v7','v7_features','tensor','read','save','sha','record','now','summarize','predict','old_predict','V7','V8','V9'):
 globals()[name]=getattr(previous,name)
V10=ROOT/'.local/vision-classifiers-v10';BASE=ROOT/'.local/vision-classifiers-v11'

def targets(samples,visibility=False):
 values=[s['observable'] if visibility else s['labels'] for s in samples]
 y=[[float(v[a] is True if visibility else v[a]=='yes') for a in AXES] for v in values]
 m=[[v[a] is not None if visibility else v[a] in ('yes','no') for a in AXES] for v in values]
 return np.array(y,dtype=np.float32),np.array(m,dtype=bool)

def v10_behavior(p,policy):
 p=np.asarray(p,dtype=np.float32);result=p[...,:5].copy()
 for j,a in enumerate(AXES):
  if a in policy['behaviorAlpha']:
   q=policy['behaviorAlpha'][a];result[...,j]=(1-q)*p[...,j]+q*p[...,15+j]
 assert policy['reader']['low']==0 and policy['reader']['high']==.5
 result[...,3]=np.maximum(p[...,3],p[...,40])
 return result

def accept(logits,threshold):
 if not 0<threshold<1 or not np.isfinite(logits).all():raise ValueError('Invalid visibility inputs')
 return np.asarray(logits)>=math.log(threshold/(1-threshold))

VARIANTS=('v7-full','v9-full-gate','v10-dual','v10-dual-gate','v11-spatial','v11-spatial-gate')

def decisions(logits,selection,p10,p9):
 p=np.asarray(logits,dtype=np.float32)
 if p.shape!=(53,) or not np.isfinite(p).all():raise ValueError('Expected53 finite outputs')
 old=v10_behavior(p,p10);new=old.copy()
 for j,k in ((3,46),(4,47)):
  new[j]=old[j]+np.float32(selection['behavior'][AXES[j]]['alpha'])*p[k]
 oldaccepted=np.array([accept(p[41+j],p10['gateThresholds'][a]) for j,a in enumerate(AXES)])
 accepted=[]
 for j,a in enumerate(AXES):
  choice=selection['gate'][a]
  if choice['mode'] not in ('old','new','and'):raise ValueError('Unknown visibility mode')
  fresh=accept(p[48+j],choice['threshold'])
  accepted.append(oldaccepted[j] if choice['mode']=='old' else fresh if choice['mode']=='new' else oldaccepted[j]&fresh)
 def answer(z,gate=None):return {a:'unknown' if gate is not None and not gate[j] else 'yes' if z[j]>=0 else 'no' for j,a in enumerate(AXES)}
 return {'v7-full':answer(p[:5]),'v9-full-gate':predict(p[15:20],p[20:25],p9['gateThresholds']),
  'v10-dual':answer(old),'v10-dual-gate':answer(old,oldaccepted),'v11-spatial':answer(new),'v11-spatial-gate':answer(new,accepted)}
