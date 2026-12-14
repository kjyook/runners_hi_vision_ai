"""Pinned v14 decisions with a phone gate and reading residual."""
import importlib.util
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('v15_previous_common',ROOT/'experiments/web-vision-classifiers-v14/common.py')
previous=importlib.util.module_from_spec(spec);spec.loader.exec_module(previous)
for name in ('hashlib','json','math','np','torch','nn','AXES','core','load_v7','v7_features','tensor','read','save','sha','record','now','summarize','targets','accept','V7','V8','V9','V10','V11','V12','V13','combine'):
 globals()[name]=getattr(previous,name)
V14=ROOT/'.local/vision-classifiers-v14';BASE=ROOT/'.local/vision-classifiers-v15'
VARIANTS=previous.VARIANTS+('v15-spatial-repair',)
def policies():return [read(v/'training/run1/selection.json') for v in (V14,V13,V12,V11,V10,V9)]
def gate_scores(p,p14,p13,p12,p11,p10):
 p=np.asarray(p);g=previous.gate_scores(p,p13,p12,p11,p10).copy()
 for k,j in enumerate(previous.GATE_AXES):
  c=p14['gate'][AXES[j]];t=c['threshold'];fresh=p[...,(64 if c['candidate']=='regional' else 62)+k]-math.log(t/(1-t))
  g[...,j]=g[...,j] if c['mode']=='old' else fresh if c['mode']=='new' else np.minimum(g[...,j],fresh) if c['mode']=='and' else np.maximum(g[...,j],fresh)
 return g
def reading_scores(p,p11,p10):return previous.previous.previous.baseline(np.asarray(p,np.float32),p11,p10)[...,3]
def decisions(p,selection,p14,p13,p12,p11,p10,p9):
 p=np.asarray(p,np.float32)
 if p.shape!=(68,) or not np.isfinite(p).all():raise ValueError('Expected68 finite outputs')
 old=previous.decisions(p[:66],p14,p13,p12,p11,p10,p9);answer=old['v14-visibility-gate'].copy();c=selection['phone']
 if c['mode'] not in ('old','new','and'):raise ValueError('Invalid phone mode')
 accepted=combine(answer['phone_interaction']!='unknown',accept(p[66],c['threshold']),c['mode'])
 answer['phone_interaction']=old['v12-replay']['phone_interaction'] if accepted else 'unknown'
 alpha=selection['reading']['alpha']
 if not math.isfinite(alpha) or alpha<0:raise ValueError('Invalid reading alpha')
 if answer['reading_or_writing']!='unknown':answer['reading_or_writing']='yes' if np.float32(reading_scores(p,p11,p10)+np.float32(alpha)*p[67])>=0 else 'no'
 return {**old,VARIANTS[-1]:answer}
