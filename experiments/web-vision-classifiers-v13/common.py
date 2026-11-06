"""Frozen v12 behavior and independent v13 observability policies."""
import importlib.util
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('v13_previous_common',ROOT/'experiments/web-vision-classifiers-v12/common.py')
previous=importlib.util.module_from_spec(spec);spec.loader.exec_module(previous)
for name in ('hashlib','json','math','np','torch','nn','AXES','core','load_v7','v7_features','tensor','read','save','sha','record','now','summarize','targets','accept','V7','V8','V9','V10','V11'):
 globals()[name]=getattr(previous,name)
V12=ROOT/'.local/vision-classifiers-v12';BASE=ROOT/'.local/vision-classifiers-v13'
VARIANTS=('v7-full','v11-spatial-gate','v12-replay','v12-replay-gate','v13-visibility-gate');GATE_AXES=(1,2,4)
def gate_scores(p,p12,p11,p10):
 p=np.asarray(p);g=previous.previous_gate_scores(p,p11,p10).copy()
 for j,k in ((2,54),(4,55)):
  c=p12['gate'][AXES[j]];t=c['threshold'];fresh=p[...,k]-math.log(t/(1-t));g[...,j]=g[...,j] if c['mode']=='old' else fresh if c['mode']=='new' else np.minimum(g[...,j],fresh)
 return g
def combine(old,fresh,mode):
 if mode not in ('old','new','and','or'):raise ValueError('Invalid gate mode')
 return old if mode=='old' else fresh if mode=='new' else old&fresh if mode=='and' else old|fresh
def decisions(p,selection,p12,p11,p10,p9):
 p=np.asarray(p,dtype=np.float32)
 if p.shape!=(62,) or not np.isfinite(p).all():raise ValueError('Expected62 finite outputs')
 old=previous.decisions(p[:56],p12,p11,p10,p9);answer=old['v12-replay-gate'].copy()
 for k,j in enumerate(GATE_AXES):
  a=AXES[j];c=selection['gate'][a]
  if c['candidate'] not in ('old','shared','regional'):raise ValueError('Invalid candidate')
  if c['candidate']=='old' and c['mode']!='old':raise ValueError('Old candidate requires old mode')
  fresh=accept(p[(59 if c['candidate']=='regional' else 56)+k],c['threshold'])
  accepted=combine(old['v12-replay-gate'][a]!='unknown',fresh,c['mode']);answer[a]=old['v12-replay'][a] if accepted else 'unknown'
 return {**{v:old[v] for v in VARIANTS[:-1]},VARIANTS[-1]:answer}
