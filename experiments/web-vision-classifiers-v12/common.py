"""Fixed prior inference and auditable v12 policies."""
import importlib.util
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('v12_previous_common',ROOT/'experiments/web-vision-classifiers-v11/common.py')
previous=importlib.util.module_from_spec(spec);spec.loader.exec_module(previous)
for name in ('hashlib','json','math','np','torch','nn','AXES','core','load_v7','v7_features','tensor','read','save','sha','record','now','summarize','targets','accept','V7','V8','V9','V10'):
 globals()[name]=getattr(previous,name)
V11=ROOT/'.local/vision-classifiers-v11';BASE=ROOT/'.local/vision-classifiers-v12'
VARIANTS=('v7-full','v10-dual-gate','v11-spatial','v11-spatial-gate','v12-replay','v12-replay-gate')
def baseline(p,p11,p10):
 p=np.asarray(p,dtype=np.float32);z=previous.v10_behavior(p,p10)
 for j,k in ((3,46),(4,47)):z[...,j]=z[...,j]+np.float32(p11['behavior'][AXES[j]]['alpha'])*p[...,k]
 return z
def previous_gate_scores(p,p11,p10):
 p=np.asarray(p);result=[]
 for j,a in enumerate(AXES):
  t=p10['gateThresholds'][a];old=p[...,41+j]-math.log(t/(1-t));c=p11['gate'][a];t=c['threshold'];fresh=p[...,48+j]-math.log(t/(1-t))
  if c['mode'] not in ('old','new','and'):raise ValueError('Invalid prior gate')
  result.append(old if c['mode']=='old' else fresh if c['mode']=='new' else np.minimum(old,fresh))
 return np.stack(result,axis=-1)
def previous_gate(p,p11,p10):return previous_gate_scores(p,p11,p10)>=0
def decisions(p,selection,p11,p10,p9):
 p=np.asarray(p,dtype=np.float32)
 if p.shape!=(56,) or not np.isfinite(p).all():raise ValueError('Expected56 finite outputs')
 old=previous.decisions(p[:53],p11,p10,p9);z=baseline(p,p11,p10);z[4]+=np.float32(selection['desk']['alpha'])*p[53]
 g=previous_gate(p,p11,p10)
 for j,k in ((2,54),(4,55)):
  c=selection['gate'][AXES[j]];fresh=accept(p[k],c['threshold'])
  if c['mode'] not in ('old','new','and'):raise ValueError('Invalid gate')
  g[j]=g[j] if c['mode']=='old' else fresh if c['mode']=='new' else g[j]&fresh
 def answer(gate=None):return {a:'unknown' if gate is not None and not gate[j] else 'yes' if z[j]>=0 else 'no' for j,a in enumerate(AXES)}
 return {**{k:old[k] for k in VARIANTS[:4]},'v12-replay':answer(),'v12-replay-gate':answer(g)}
