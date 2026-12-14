"""Separate learnability of the visual label from its conditional yes/no value.

The first head predicts reviewed knowability, not mental concentration. The
second sees only known training labels. Neither head changes the legacy model.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
from pathlib import Path
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from auxiliary import FieldHead, fit as fit_binary
from features import read, sha, verify_unchanged, write
from multitask import assess
from train import (CLASSES, SPLITS, fit_head, group_folds, legacy_encoding,
                   load_data, save_model, select_development_variant)


def branch_data(y, indices, branch):
    if branch not in ('knowability', 'conditional'):
        raise ValueError('Unknown factorized branch')
    if not set(y.tolist()).issubset({0,1,2}):
        raise ValueError('Unexpected study label')
    selected = list(indices) if branch=='knowability' else [i for i in indices if y[i]!=2]
    target = (y[selected]!=2).long() if branch=='knowability' else y[selected]
    if set(target.tolist())!={0,1}:
        raise ValueError('Each branch requires both training/selection classes')
    return selected, target


def compose_log_probabilities(known_logits, conditional_logits):
    if (known_logits.ndim!=2 or known_logits.shape[1]!=2
            or conditional_logits.shape!=known_logits.shape):
        raise ValueError('Expected matching Nx2 branch logits')
    k=F.log_softmax(known_logits,dim=1)
    q=F.log_softmax(conditional_logits,dim=1)
    return torch.stack((k[:,1]+q[:,0],k[:,1]+q[:,1],k[:,0]),dim=1)


class FactorizedHead(nn.Module):
    def __init__(self, inputs, known_hidden=0, conditional_hidden=0):
        super().__init__()
        self.knowability=FieldHead(inputs,2,known_hidden)
        self.conditional=FieldHead(inputs,2,conditional_hidden)

    def forward(self,x):
        return compose_log_probabilities(self.knowability(x),self.conditional(x))


def fit_branch(x,y,rows,fit_ids,valid_ids,branch,hidden,epochs,seed):
    fi,fy=branch_data(y,fit_ids,branch);vi,vy=branch_data(y,valid_ids,branch)
    model,info=fit_binary(x[fi],fy,x[vi],vy,2,hidden,epochs,seed)
    info.update(branch=branch,trainingSampleIds=[rows[i]['sampleId'] for i in fi],
                selectionSampleIds=[rows[i]['sampleId'] for i in vi],
                trainingClassCounts=torch.bincount(fy,minlength=2).tolist(),
                normalizationPopulation='Branch fitting samples only')
    return model,info


def run(args):
    start=time.monotonic();args.out.mkdir(parents=True,exist_ok=False)
    x,y,rows=load_data(args.labels,args.inventory,args.cache)
    ids={s:[i for i,r in enumerate(rows) if r['split']==s] for s in SPLITS}
    train,valid,cal=(ids[s] for s in SPLITS)
    files=[args.labels,args.inventory,args.cache/'index.json',args.cache/'features.npy',args.cache/'a-logits.npy',
           *[Path(__file__).with_name(n) for n in ('factorized_learning.py','auxiliary.py','multitask.py','train.py','calibration.py','features.py')]]
    frozen={str(p.resolve()):sha(p) for p in files}
    write(args.out/'pre-fit.json',{'sources':frozen,'seed':args.seed,'threads':1,'epochs':args.epochs,
          'patience':60,'branchCandidatesHidden':[0,64],'classWeighting':'none','fusionOOFFolds':3,
          'featureIndex':{'path':str((args.cache/'index.json').resolve()),'sha256':sha(args.cache/'index.json')},
          'branchLabels':{'knowability':['unknown','known'],'conditional':['no','yes']},
          'splitSampleIds':{s:[rows[i]['sampleId'] for i in ix] for s,ix in ids.items()},
          'selection':'Independent branch selection NLL; no calibration labels in branch fitting.',
          'scope':'Post-development-error architecture experiment, not a preregistered final test.'})
    selected={};branch_reports={}
    for branch in ('knowability','conditional'):
        candidates=[]
        for hidden in (0,64):
            model,info=fit_branch(x,y,rows,train,valid,branch,hidden,args.epochs,args.seed)
            write(args.out/f'{branch}-hidden{hidden}-history.json',info)
            candidates.append((info['selectionNll'],hidden,model,info))
        _,hidden,model,info=min(candidates,key=lambda c:(c[0],c[1]))
        selected[branch]=(hidden,model);branch_reports[branch]=info
    model=FactorizedHead(x.shape[1],selected['knowability'][0],selected['conditional'][0])
    model.knowability=selected['knowability'][1];model.conditional=selected['conditional'][1];model.eval()
    torch.save({'modelKind':'focus-factorized-learning-v1','inputs':x.shape[1],
                'knownHidden':selected['knowability'][0],'conditionalHidden':selected['conditional'][0],
                'classes':list(CLASSES),'state_dict':model.state_dict(),'seed':args.seed,
                'branchTrainingSamples':{k:v['trainingSampleIds'] for k,v in branch_reports.items()}},args.out/'b.pt')
    write(args.out/'selected-branches.json',branch_reports)
    with torch.no_grad():b_logits=model(x)
    oof=torch.empty((len(rows),3));proof=[]
    for number,held in enumerate(group_folds(rows,train,3)):
        fi=[i for i in train if i not in set(held)]
        models={};details={}
        for branch,(hidden,_) in selected.items():
            models[branch],details[branch]=fit_branch(x,y,rows,fi,valid,branch,hidden,args.epochs,args.seed+number+1)
        with torch.no_grad():
            oof[held]=compose_log_probabilities(models['knowability'](x[held]),models['conditional'](x[held]))
        proof.append({'fold':number,'fitSampleIds':[rows[i]['sampleId'] for i in fi],
                      'heldSampleIds':[rows[i]['sampleId'] for i in held],
                      'branches':{b:{k:v[k] for k in ('selectedEpoch','trainingSampleIds','trainingClassCounts')} for b,v in details.items()}})
    a=legacy_encoding(rows);inference_x=torch.cat((torch.softmax(b_logits,1),a),1)
    fusion_x=inference_x.clone();fusion_x[train,:3]=torch.softmax(oof[train],1)
    fusion,info=fit_head(fusion_x[train],y[train],fusion_x[valid],y[valid],0,args.epochs,args.seed,class_weighting='none')
    info['seed']=args.seed;save_model(args.out/'fusion.pt',fusion,info,[rows[i] for i in train])
    write(args.out/'fusion-history.json',info);write(args.out/'fusion-proof.json',{'folds':proof})
    with torch.no_grad():variants={'b':b_logits,'a+b':fusion(inference_x)}
    reports={};details=[]
    for name,logits in variants.items():
        reports[name],predicted=assess(logits,y,rows,ids,name);details.extend(predicted)
        reports[name]['checkpoint']=str((args.out/('b.pt' if name=='b' else 'fusion.pt')).resolve())
        reports[name]['checkpointSha256']=sha(reports[name]['checkpoint'])
    nll={name:float(F.cross_entropy(logits[valid],y[valid])) for name,logits in variants.items()}
    selection=select_development_variant(reports,nll)
    verify_unchanged(frozen);verify_unchanged(read(args.cache/'before.json')['sources'])
    write(args.out/'predictions.json',{'rows':details,'classes':CLASSES})
    write(args.out/'result.json',{'completedAtUtc':datetime.now(timezone.utc).isoformat(),
          **selection,'variants':reports,'seconds':time.monotonic()-start,
          'existingModelSourcesUnchanged':True,'operationalReady':False,'independentFinalTest':False,
          'limitations':['Synthetic agent labels, not intended-use independent evidence.',
                         'Knowability and conditional outputs are separate learned tasks; not mental focus.',
                         'Dedicated checkpoint requires its own export/browser support.']})
    print({'out':str(args.out),'selectedVariant':selection['selectedVariant'],
           'hidden':{k:v[0] for k,v in selected.items()}})


if __name__=='__main__':
    p=argparse.ArgumentParser()
    for key in ('labels','inventory','cache','out'):p.add_argument('--'+key,type=Path,required=True)
    p.add_argument('--seed',type=int,default=20261102);p.add_argument('--epochs',type=int,default=400)
    a=p.parse_args()
    if a.epochs<1:p.error('epochs must be positive')
    torch.set_num_threads(1);torch.set_num_interop_threads(1);run(a)
