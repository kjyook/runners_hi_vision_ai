"""Stage one: fixed v7 on preassigned diagnostic families only."""
import torch
from common import *

torch.set_num_threads(4)
manifest=BASE/'dataset/diagnostic.json';samples=read(manifest)['samples']
assert {s['split'] for s in samples}=={'diagnostic'}
model=load_v7();items=[(s,v,0) for s in samples for v in ('full','roi')]
_,logits,proof=extract(model,items);rows=[]
for i,s in enumerate(samples):
    rows.append({**s,'predictions':{'A-full':predictions(logits[i*2]),'B-roi':predictions(logits[i*2+1])},
                 'logits':{'A-full':logits[i*2].tolist(),'B-roi':logits[i*2+1].tolist()},
                 'observableForVariant':{'A-full':observability(s,'full'),'B-roi':observability(s,'roi')}})
result={'at':now(),'manifest':record(manifest),'baseline':record(V7/'v7-selected.pt'),'rows':rows,'inputProof':proof,
        'metrics':{v:summarize(rows,v) for v in ('A-full','B-roi')}}
save(BASE/'diagnostic/result.json',result)
print(__import__('json').dumps(result['metrics'],ensure_ascii=False))
