"""Separate observability from activity using existing reviewed labels only.

The gate learns known versus unknown; activity learns no versus yes using only
known rows. These are dataset observation targets, not gaze or mental focus.
"""
from __future__ import annotations
import argparse
import copy
from datetime import datetime,timezone
from pathlib import Path
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from features import read,write,sha,verify_unchanged
from train import (CLASSES,SPLITS,seed_all,load_data,group_folds,legacy_encoding,
                   fit_head,save_model,select_development_variant)
from multitask import assess

KIND='separate-observability-activity-v1'


class BinaryHead(nn.Module):
    def __init__(self,inputs,hidden=64):
        super().__init__()
        self.register_buffer('mean',torch.zeros(inputs));self.register_buffer('scale',torch.ones(inputs))
        self.layers=nn.Linear(inputs,1) if not hidden else nn.Sequential(nn.Linear(inputs,hidden),nn.ReLU(),nn.Linear(hidden,1))

    def normalize_from(self,x):
        self.mean.copy_(x.mean(0));self.scale.copy_(x.std(0,unbiased=False).clamp_min(.1))

    def forward(self,x):
        return self.layers(((x-self.mean)/self.scale).clamp(-8,8)).squeeze(-1)


def joint_log_probabilities(gate,activity):
    if gate.ndim!=1 or activity.shape!=gate.shape:
        raise ValueError('Expected matching one-dimensional binary logits')
    return torch.stack((F.logsigmoid(gate)+F.logsigmoid(-activity),
                        F.logsigmoid(gate)+F.logsigmoid(activity),F.logsigmoid(-gate)),1)


class HierarchicalHead(nn.Module):
    def __init__(self,inputs,hidden=64):
        super().__init__();self.gate=BinaryHead(inputs,hidden);self.activity=BinaryHead(inputs,hidden)

    def forward(self,x):
        return joint_log_probabilities(self.gate(x),self.activity(x))


def component_data(x,y):
    if x.ndim!=2 or y.shape!=(len(x),) or not torch.isin(y,torch.tensor([0,1,2])).all():
        raise ValueError('Expected feature rows and literal no/yes/unknown classes')
    known=y!=2
    return {'gate':(x,known.float()),'activity':(x[known],y[known].float())}


def fit_binary(x,y,vx,vy,hidden,epochs,seed):
    if (epochs<1 or x.ndim!=2 or vx.ndim!=2 or x.shape[1]!=vx.shape[1]
            or y.shape!=(len(x),) or vy.shape!=(len(vx),)
            or set(y.tolist())!={0.,1.} or set(vy.tolist())!={0.,1.}
            or not torch.isfinite(x).all() or not torch.isfinite(vx).all()):
        raise ValueError('Binary fit needs finite features and both classes in train/selection')
    seed_all(seed);model=BinaryHead(x.shape[1],hidden);model.normalize_from(x)
    optimizer=torch.optim.AdamW(model.parameters(),lr=.002,weight_decay=.03)
    best=float('inf');state=None;best_epoch=0;history=[]
    for epoch in range(epochs+1):
        if epoch:
            optimizer.zero_grad();loss=F.binary_cross_entropy_with_logits(model(x),y)
            loss.backward();nn.utils.clip_grad_norm_(model.parameters(),2.);optimizer.step()
        with torch.no_grad():
            train_loss=float(F.binary_cross_entropy_with_logits(model(x),y))
            valid_loss=float(F.binary_cross_entropy_with_logits(model(vx),vy))
        history.append({'epoch':epoch,'trainLoss':train_loss,'selectionLoss':valid_loss})
        if valid_loss<best-1e-6:
            best,best_epoch,state=valid_loss,epoch,copy.deepcopy(model.state_dict())
        if epoch-best_epoch>=80:break
    model.load_state_dict(state)
    return model.eval(),{'seed':seed,'hidden':hidden,'epochsRun':len(history)-1,'selectedEpoch':best_epoch,
        'selectionLoss':best,'history':history,'trainingRows':len(x),'selectionRows':len(vx),
        'classCounts':torch.bincount(y.long(),minlength=2).tolist(),'classWeighting':'none',
        'normalizationScope':'only this component training rows'}


def fit_hierarchy(x,y,vx,vy,epochs=400,seed=20261102,hidden=64):
    data=component_data(x,y);valid=component_data(vx,vy)
    model=HierarchicalHead(x.shape[1],hidden);info={}
    for name,offset in (('gate',0),('activity',10000)):
        fitted,info[name]=fit_binary(*data[name],*valid[name],hidden,epochs,seed+offset)
        getattr(model,name).load_state_dict(fitted.state_dict())
    return model.eval().requires_grad_(False),info


def save_hierarchy(path,model,rows,seed,hidden=64):
    torch.save({'modelKind':KIND,'inputs':model.gate.mean.numel(),'hidden':hidden,'classes':list(CLASSES),
        'seed':seed,'state_dict':model.state_dict(),'trainingSampleIds':[r['sampleId'] for r in rows],
        'activityTrainingSampleIds':[r['sampleId'] for r in rows if r['study_visual_support']!='unknown'],
        'gateTarget':'known versus unknown observation labels','activityTarget':'no versus yes; known rows only'},path)


def load_hierarchy(path):
    value=torch.load(path,map_location='cpu',weights_only=True)
    if value.get('modelKind')!=KIND or value.get('classes')!=list(CLASSES):
        raise ValueError('Incompatible hierarchical checkpoint or class order')
    model=HierarchicalHead(value['inputs'],value['hidden']);model.load_state_dict(value['state_dict'],strict=True)
    return model.eval().requires_grad_(False)


def run(args):
    args.out.mkdir(parents=True,exist_ok=False);started=time.monotonic()
    plan=read(args.plan);verify_unchanged(plan['sources'])
    x,y,rows=load_data(args.labels,args.inventory,args.cache)
    ids={s:[i for i,r in enumerate(rows) if r['split']==s] for s in SPLITS};train,valid,cal=(ids[s] for s in SPLITS)
    files=[args.plan,args.labels,args.inventory,args.cache/'index.json',args.cache/'features.npy',args.cache/'a-logits.npy',
           *[Path(__file__).with_name(p) for p in ('hierarchical.py','train.py','multitask.py','calibration.py','features.py')]]
    frozen={str(p.resolve()):sha(p) for p in files}
    write(args.out/'pre-fit.json',{'sources':frozen,'modelKind':KIND,'seed':args.seed,'epochs':args.epochs,
        'hiddenPerComponent':64,'fusionHidden':16,'OOFFolds':3,'classWeighting':'none','threads':1,
        'trainSampleIds':[rows[i]['sampleId'] for i in train],'activityTrainSampleIds':[rows[i]['sampleId'] for i in train if y[i]!=2],
        'selection':'Separate binary validation losses; no architecture search','normalization':'gate all fit rows;activity known fit rows',
        'capacityDifference':'Two independent64-wide networks; more parameters than one64-wide3-way network',
        'derivedTargetsOnly':True,'operationalReady':False,'independentFinalTest':False})
    model,info=fit_hierarchy(x[train],y[train],x[valid],y[valid],args.epochs,args.seed)
    save_hierarchy(args.out/'b.pt',model,[rows[i] for i in train],args.seed)
    write(args.out/'b-history.json',info)
    with torch.inference_mode():b_logits=model(x)
    oof=torch.empty_like(b_logits);proof=[];seen=[]
    for number,held in enumerate(group_folds(rows,train,3)):
        fit=[i for i in train if i not in set(held)]
        assert not {rows[i]['componentId'] for i in fit}&{rows[i]['componentId'] for i in held}
        fold,history=fit_hierarchy(x[fit],y[fit],x[valid],y[valid],args.epochs,args.seed+number+1)
        path=args.out/f'oof-{number}.pt';save_hierarchy(path,fold,[rows[i] for i in fit],args.seed+number+1)
        with torch.inference_mode():oof[held]=fold(x[held])
        seen+=held;proof.append({'fold':number,'fitSampleIds':[rows[i]['sampleId'] for i in fit],
            'heldSampleIds':[rows[i]['sampleId'] for i in held],'activityFitSampleIds':[rows[i]['sampleId'] for i in fit if y[i]!=2],
            'checkpoint':str(path),'sha256':sha(path),'componentHistory':history})
    assert sorted(seen)==sorted(train) and len(seen)==len(set(seen))
    write(args.out/'oof-proof.json',{'folds':proof,'trainingRowsHeldExactlyOnce':True,'rows':len(train)})
    a=legacy_encoding(rows);fx=torch.cat((torch.softmax(b_logits,1),a),1);tx=fx.clone()
    tx[train,:3]=torch.softmax(oof[train],1)
    fusion,finfo=fit_head(tx[train],y[train],fx[valid],y[valid],16,args.epochs,args.seed,class_weighting='none')
    finfo['seed']=args.seed;save_model(args.out/'fusion.pt',fusion,finfo,[rows[i] for i in train]);write(args.out/'fusion-history.json',finfo)
    with torch.inference_mode():all_logits={'b':b_logits,'a+b-mlp16':fusion(fx)}
    reports={};details=[]
    for name,logits in all_logits.items():
        report,output=assess(logits,y,rows,ids,name);path=args.out/('b.pt' if name=='b' else 'fusion.pt')
        report.update(checkpoint=str(path),checkpointSha256=sha(path),modelKind=KIND if name=='b' else 'legacy-head',hidden=64 if name=='b' else 16)
        reports[name]=report;details+=output
    selected=select_development_variant(reports,{name:float(F.cross_entropy(logits[valid],y[valid])) for name,logits in all_logits.items()})
    verify_unchanged(frozen);verify_unchanged(plan['sources']);verify_unchanged(read(args.cache/'before.json')['sources'])
    write(args.out/'predictions.json',{'rows':details,'classes':CLASSES})
    write(args.out/'result.json',{'completedAtUtc':datetime.now(timezone.utc).isoformat(),**selected,'variants':reports,
        'seconds':time.monotonic()-started,'modelKind':KIND,'existingASourcesUnchanged':True,
        'operationalReady':False,'independentFinalTest':False,'limits':plan['limits']})
    print({'output':str(args.out),'selectedVariant':selected['selectedVariant'],'seconds':time.monotonic()-started})
    for name,value in selected['selectionAssessment']['candidates'].items():print(name,value['failedCriteria'])


if __name__=='__main__':
    p=argparse.ArgumentParser()
    for name in ('plan','labels','inventory','cache','out'):p.add_argument('--'+name,type=Path,required=True)
    p.add_argument('--epochs',type=int,default=400);p.add_argument('--seed',type=int,default=20261102)
    args=p.parse_args();torch.set_num_threads(1);torch.set_num_interop_threads(1);run(args)
