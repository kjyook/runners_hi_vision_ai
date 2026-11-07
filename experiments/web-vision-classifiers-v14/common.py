"""Frozen v13 behavior, phone/read observability only."""
import importlib.util
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('v14_previous_common',ROOT/'experiments/web-vision-classifiers-v13/common.py')
previous=importlib.util.module_from_spec(spec);spec.loader.exec_module(previous)
for name in ('hashlib','json','math','np','torch','nn','AXES','core','load_v7','v7_features','tensor','read','save','sha','record','now','summarize','targets','accept','V7','V8','V9','V10','V11','V12','combine'):
 globals()[name]=getattr(previous,name)
V13=ROOT/'.local/vision-classifiers-v13';BASE=ROOT/'.local/vision-classifiers-v14'
VARIANTS=previous.VARIANTS+('v14-visibility-gate',);GATE_AXES=(2,3)
def gate_scores(p,p13,p12,p11,p10):
 p=np.asarray(p);g=previous.gate_scores(p,p12,p11,p10).copy()
 for k,j in enumerate(previous.GATE_AXES):
  c=p13['gate'][AXES[j]];t=c['threshold'];fresh=p[...,(59 if c['candidate']=='regional' else 56)+k]-math.log(t/(1-t))
  g[...,j]=g[...,j] if c['mode']=='old' else fresh if c['mode']=='new' else np.minimum(g[...,j],fresh) if c['mode']=='and' else np.maximum(g[...,j],fresh)
 return g
def decisions(p,selection,p13,p12,p11,p10,p9):
 p=np.asarray(p,dtype=np.float32)
 if p.shape!=(66,) or not np.isfinite(p).all():raise ValueError('Expected66 finite outputs')
 old=previous.decisions(p[:62],p13,p12,p11,p10,p9);answer=old['v13-visibility-gate'].copy()
 for k,j in enumerate(GATE_AXES):
  a=AXES[j];c=selection['gate'][a]
  if c['candidate'] not in ('old','shared','regional'):raise ValueError('Invalid candidate')
  if c['candidate']=='old' and c['mode']!='old':raise ValueError('Old candidate requires old mode')
  fresh=accept(p[(64 if c['candidate']=='regional' else 62)+k],c['threshold'])
  accepted=combine(old['v13-visibility-gate'][a]!='unknown',fresh,c['mode']);answer[a]=old['v12-replay'][a] if accepted else 'unknown'
 return {**old,VARIANTS[-1]:answer}
