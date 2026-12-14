"""Offline fit, pre-test selection, and paired full/crop/selective evaluation."""
import argparse
import copy
import json
import os
import signal
import time
import onnx
from torch.nn import functional as F
from common import *

STOP=False

class Combined(nn.Module):
    def __init__(self,base):
        super().__init__();self.base=base
        self.head=nn.Sequential(copy.deepcopy(base.baseline.head[0]),nn.ReLU(),nn.Linear(128,5))
        with torch.no_grad():
            self.head[2].weight.copy_(torch.cat((base.baseline.head[2].weight,base.desk.weight)))
            self.head[2].bias.copy_(torch.cat((base.baseline.head[2].bias,base.desk.bias)))
        self.head.requires_grad_(True)
        self.gate=nn.Linear(1280,5)
    def forward(self,images):
        z,old=v7_features(self.base,images)
        return torch.cat((old,self.head(z),self.gate(z)),dim=1)

def masked_balanced(logits,targets,mask):
    loss=F.binary_cross_entropy_with_logits(logits,targets,reduction='none');parts=[]
    for axis in range(targets.shape[1]):
        pos=mask[:,axis]&(targets[:,axis]==1);neg=mask[:,axis]&(targets[:,axis]==0)
        terms=[loss[m,axis].mean() for m in (pos,neg) if m.any()]
        if terms:parts.append(torch.stack(terms).mean())
    if not parts:raise ValueError('No supervised values')
    return torch.stack(parts).mean()

def label_tensors(items,visibility=False):
    y=[];mask=[]
    for s,view,_ in items:
        values=observability(s,view) if visibility else s['labels']
        y.append([float(values[a] is True if visibility else values[a]=='yes') for a in AXES])
        mask.append([values[a] is not None if visibility else values[a] in ('yes','no') for a in AXES])
    return torch.tensor(y),torch.tensor(mask,dtype=torch.bool)

def atomic_checkpoint(path,data):
    tmp=path.with_suffix('.tmp');torch.save(data,tmp);os.replace(tmp,path)

def loop(module,loss_fn,val_fn,lr,name,out):
    opt=torch.optim.AdamW(module.parameters(),lr=lr,weight_decay=.01)
    history=[];best=float('inf');best_state=None;best_epoch=0;start=time.monotonic()
    for epoch in range(401):
        if epoch:
            opt.zero_grad();loss=loss_fn();loss.backward();nn.utils.clip_grad_norm_(module.parameters(),1);opt.step()
        with torch.no_grad():vl=float(val_fn());tl=float(loss_fn())
        if vl<best-1e-5:best,best_epoch,best_state=vl,epoch,copy.deepcopy(module.state_dict())
        history.append({'epoch':epoch,'trainLoss':tl,'validationLoss':vl,'bestEpoch':best_epoch})
        atomic_checkpoint(out/f'{name}-recovery.pt',{'epoch':epoch,'state':module.state_dict(),'optimizer':opt.state_dict(),'best':best_state,'bestEpoch':best_epoch,'history':history})
        if epoch%50==0:print(name,epoch,round(tl,5),round(vl,5),flush=True)
        if STOP:raise RuntimeError('Interrupted; completed-epoch recovery saved; no test access.')
        if epoch-best_epoch>=60:break
    module.load_state_dict(best_state)
    save(out/f'{name}-history.json',history)
    return {'bestEpoch':best_epoch,'completedEpochs':history[-1]['epoch'],'bestValidationLoss':best,'elapsedSeconds':time.monotonic()-start}

def choose_gate(scores,labels):
    results={}
    for j,axis in enumerate(AXES):
        yes=labels[:,j].numpy().astype(bool);noyes=~yes;choices=[]
        for threshold in (.3,.5,.7,.9):
            accept=scores[:,j]>=threshold
            coverage=float(accept[yes].mean()) if yes.any() else 0
            reject=float((~accept[noyes]).mean()) if noyes.any() else 1
            choices.append({'threshold':threshold,'coverage':coverage,'rejectRate':reject,'balancedAccuracy':(coverage+reject)/2})
        qualified=[c for c in choices if c['rejectRate']>=.9]
        best=min(qualified,key=lambda c:(-c['coverage'],abs(c['threshold']-.5),c['threshold'])) if qualified else min(choices,key=lambda c:(-c['balancedAccuracy'],abs(c['threshold']-.5),c['threshold']))
        results[axis]={**best,'rejectGoalMet':bool(qualified),'choices':choices}
    return results

def fit():
    core.set_seed(20261015);out=BASE/'training/run1';out.mkdir(parents=True,exist_ok=False)
    manifest_path=BASE/'dataset/trainval.json';manifest=read(manifest_path);samples=manifest['samples']
    assert all(s['split'] in ('train','validation') for s in samples),'Fit rejects test/diagnostic rows before images'
    source={str(p.relative_to(ROOT)):sha(p) for p in Path(__file__).parent.glob('*.py')}
    save(out/'pre-fit.json',{'at':now(),'manifest':record(manifest_path),'baseline':record(V7/'v7-selected.pt'),
                            'protocol':record(Path(__file__).parent/'README.md'),'sources':source,
                            'objective':'new train balanced BCE + 0.5 legacy balanced BCE + 0.02 legacy logit MSE',
                            'selectionObjective':'0.5 new-validation balanced BCE + 0.5 original-v7-validation balanced BCE',
                            'augmentation':'Original and horizontal mirror; legacy replay both full and fixed crop. Gate only explicit new visibility labels.'})
    base=load_v7();model=Combined(base).eval()
    frozen={k:v.clone() for k,v in base.state_dict().items()}
    train=[];valid=[]
    for s in samples:
        if s['split']=='train':
            views=('full','roi') if s['cohort'].startswith('legacy') else ('roi',)
            train.extend((s,v,a) for v in views for a in (0,1))
        else:valid.append((s,'full' if s['cohort'].startswith('legacy') else 'roi',0))
    tx,old_logits,tp=extract(base,train);vx,old_v, vp=extract(base,valid)
    y,mask=label_tensors(train);vy,vmask=label_tensors(valid)
    new=torch.tensor([s['cohort']=='new-train' for s,_,_ in train]);legacy=~new
    vnew=torch.tensor([s['cohort']=='new-validation' for s,_,_ in valid]);vlegacy=~vnew
    assert new.sum()==128 and legacy.sum()==480 and vnew.sum()==32 and vlegacy.sum()==24
    def train_loss():
        p=model.head(tx)
        return masked_balanced(p[new],y[new],mask[new])+.5*masked_balanced(p[legacy],y[legacy],mask[legacy])+.02*F.mse_loss(p[legacy],old_logits[legacy])
    def val_loss():
        p=model.head(vx)
        return .5*masked_balanced(p[vnew],vy[vnew],vmask[vnew])+.5*masked_balanced(p[vlegacy],vy[vlegacy],vmask[vlegacy])
    behavior=loop(model.head,train_loss,val_loss,.0003,'behavior',out)
    # Learned visibility reads pixels/features, never scenario labels during inference.
    gy,gm=label_tensors(train,True);gvy,gvm=label_tensors(valid,True)
    assert gm[new].all() and gvm[vnew].all()
    mean=tx[new].mean(0);scale=tx[new].std(0,unbiased=False).clamp_min(1e-3)
    gx=(tx[new]-mean)/scale;gvx=(vx[vnew]-mean)/scale
    linear=nn.Linear(1280,5);nn.init.zeros_(linear.weight);nn.init.zeros_(linear.bias)
    gate=loop(linear,lambda:masked_balanced(linear(gx),gy[new],gm[new]),lambda:masked_balanced(linear(gvx),gvy[vnew],gvm[vnew]),.003,'visibility',out)
    with torch.no_grad():
        model.gate.weight.copy_(linear.weight/scale)
        model.gate.bias.copy_(linear.bias-(linear.weight*mean/scale).sum(1))
        assert torch.allclose(model.gate(vx[vnew]),linear(gvx),atol=.0001,rtol=.0001)
        gate_scores=torch.sigmoid(model.gate(vx[vnew])).numpy()
    gate_choices=choose_gate(gate_scores,gvy[vnew]);thresholds={a:c['threshold'] for a,c in gate_choices.items()}
    assert all(torch.equal(v,base.state_dict()[k]) for k,v in frozen.items())
    ckpt=out/'v8-selected.pt';torch.save({'state_dict':model.state_dict(),'gateThresholds':thresholds,'axes':AXES},ckpt)
    model.eval().requires_grad_(False)
    path=out/'v8-selected.onnx';reference=tensor(valid[0][0],valid[0][1])[None]
    torch.onnx.export(model,reference,str(path),input_names=['images'],output_names=['logits'],opset_version=17,dynamo=False,do_constant_folding=True)
    onnx.checker.check_model(onnx.load(str(path)));session=core.session(path);parity=[]
    for s,v,a in valid:
        x=tensor(s,v,a)[None]
        with torch.inference_mode():p=model(x).numpy()[0]
        q=session.run(['logits'],{'images':x.numpy()})[0][0]
        assert np.allclose(p,q,atol=.001,rtol=.001)
        assert predictions(p[5:10],p[10:],thresholds)==predictions(q[5:10],q[10:],thresholds)
        parity.append({'sampleId':s['sampleId'],'maxAbsError':float(abs(p-q).max())})
    save(out/'feature-provenance.json',{'train':tp,'validation':vp,'featureSource':'fixed v7 backbone1280 with original normalization',
                                      'trainFeatureRows':len(train),'trainOriginalPhotos':184})
    save(out/'selection.json',{'selectedAt':now(),'modelId':'v8-robustness-candidate','behavior':behavior,'visibility':gate,
                              'gateThresholds':thresholds,'gateChoices':gate_choices,'axes':AXES,'behaviorThresholds':dict.fromkeys(AXES,.5),
                              'checkpoint':record(ckpt),'onnx':record(path),'manifest':record(manifest_path),
                              'baseUnchanged':True,'validationParity':parity,'totalParameters':sum(p.numel() for p in model.parameters())})
    print('SELECTED',json.dumps({'behavior':behavior,'visibility':gate,'gateThresholds':thresholds,'onnx':record(path)}),flush=True)

VARIANTS=('A-full','B-roi','C-roi-gate','D-trained-roi-gate','E-trained-roi','F-trained-full')

def evaluate():
    out=BASE/'evaluation';out.mkdir(parents=True,exist_ok=False)
    selection_path=BASE/'training/run1/selection.json';selection=read(selection_path)
    assert sha(selection['onnx']['path'])==selection['onnx']['sha256']
    data_path=BASE/'dataset/evaluation.json';data=read(data_path)
    session=core.session(selection['onnx']['path']);v7session=core.session(V7/'v7-selected.onnx')
    train=read(BASE/'dataset/trainval.json')['samples']
    for key in ('sampleId','sha256','groupId'):
        assert not {s[key] for s in train}&{s[key] for s in data['samples']}
    thresholds=selection['gateThresholds'];rows=[]
    for i,s in enumerate(data['samples']):
        full=tensor(s,'full')[None].numpy();roi=tensor(s,'roi')[None].numpy()
        pf=session.run(['logits'],{'images':full})[0][0];pr=session.run(['logits'],{'images':roi})[0][0]
        old=v7session.run(['logits'],{'images':full})[0][0]
        assert np.allclose(pf[:5],old,atol=.001,rtol=.001)
        assert predictions(pf[:5])==predictions(old)
        preds={'A-full':predictions(old),'B-roi':predictions(pr[:5]),
               'C-roi-gate':predictions(pr[:5],pr[10:],thresholds),'D-trained-roi-gate':predictions(pr[5:10],pr[10:],thresholds),
               'E-trained-roi':predictions(pr[5:10]),'F-trained-full':predictions(pf[5:10])}
        rows.append({**s,'predictions':preds,'observableForVariant':{v:observability(s,'full' if v in ('A-full','F-trained-full') else 'roi') for v in VARIANTS},
                     'fullLogits':pf.tolist(),'roiLogits':pr.tolist(),'v7ReferenceLogits':old.tolist(),
                     'fullInputSha256':hashlib.sha256(full.tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(roi.tobytes()).hexdigest()})
        if (i+1)%64==0:print('evaluated',i+1,flush=True)
    cohorts={}
    for cohort in dict.fromkeys(s['cohort'] for s in rows):
        group=[s for s in rows if s['cohort']==cohort]
        cohorts[cohort]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
    scenarios={}
    for scenario in dict.fromkeys(s['scenario'] for s in rows if s['cohort']=='new-test'):
        group=[s for s in rows if s['cohort']=='new-test' and s['scenario']==scenario]
        scenarios[scenario]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
    result={'at':now(),'selection':record(selection_path),'dataset':record(data_path),'rows':rows,'cohorts':cohorts,'scenarios':scenarios,
            'limitations':['Synthetic adults, one agent pixel review, family-correlated pictures.','Fixed central crop is not automatic tracking.','Prior 264 photos exposed; regression diagnostic only.','No test-driven reselection.']}
    save(out/'result.json',result)
    for cohort,c in cohorts.items():
        print(cohort)
        for v in VARIANTS:
            print(v,{a:f"{m['correct']}/{m['known']} (abstain {m['abstained']}, reject {m['unobservableRejected']}/{m['unobservableTotal']})" for a,m in c['metrics'][v].items()})

if __name__=='__main__':
    def stop(signum,frame):
        global STOP
        STOP=True
    signal.signal(signal.SIGINT,stop);signal.signal(signal.SIGTERM,stop)
    torch.set_num_threads(4);torch.set_num_interop_threads(1)
    p=argparse.ArgumentParser();p.add_argument('mode',choices=['fit','evaluate']);args=p.parse_args()
    fit() if args.mode=='fit' else evaluate()
