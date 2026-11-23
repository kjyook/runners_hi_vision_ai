"""Train full-frame behavior and independent visibility; select before test access."""
import argparse
import copy
import os
import signal
import time
import onnx
from torch.nn import functional as F
from common import *

STOP=False
VARIANTS=('v7-full','v8-roi-gate','v8-roi','v8-full','v9-full','v9-full-gate')

def behavior_head(base):
    head=nn.Sequential(copy.deepcopy(base.baseline.head[0]),nn.ReLU(),nn.Linear(128,5))
    with torch.no_grad():
        head[2].weight.copy_(torch.cat((base.baseline.head[2].weight,base.desk.weight)))
        head[2].bias.copy_(torch.cat((base.baseline.head[2].bias,base.desk.bias)))
    return head.requires_grad_(True)

class Comparison(nn.Module):
    def __init__(self,base):
        super().__init__();self.base=base;self.head=behavior_head(base);self.gate=nn.Linear(1280,5)
        self.v8head=behavior_head(base);self.v8gate=nn.Linear(1280,5)
        selection=read(V8/'training/run1/selection.json')
        assert sha(selection['checkpoint']['path'])==selection['checkpoint']['sha256']
        state=torch.load(selection['checkpoint']['path'],map_location='cpu',weights_only=True)['state_dict']
        for name,prefix in ((self.v8head,'head.'),(self.v8gate,'gate.')):
            name.load_state_dict({k[len(prefix):]:v for k,v in state.items() if k.startswith(prefix)})
            name.requires_grad_(False)
        self.register_buffer('alpha',torch.ones(5))
    def forward(self,images):
        z,original=v7_features(self.base,images)
        mixed=(1-self.alpha)*original+self.alpha*self.head(z)
        return torch.cat((original,self.v8head(z),self.v8gate(z),mixed,self.gate(z)),dim=1)

def masked_loss(logits,y,mask):
    loss=F.binary_cross_entropy_with_logits(logits,y,reduction='none');terms=[]
    for j in range(y.shape[1]):
        class_terms=[loss[m,j].mean() for v in (0,1) if (m:=mask[:,j]&(y[:,j]==v)).any()]
        if class_terms:terms.append(torch.stack(class_terms).mean())
    if not terms:raise ValueError('No known labels')
    return torch.stack(terms).mean()

def targets(items,visibility=False):
    y=[];m=[]
    for s,_,_ in items:
        labels=s['observable'] if visibility else s['labels']
        y.append([float(labels[a] is True if visibility else labels[a]=='yes') for a in AXES])
        m.append([labels[a] is not None if visibility else labels[a] in ('yes','no') for a in AXES])
    return torch.tensor(y),torch.tensor(m,dtype=torch.bool)

def loop(module,train_fn,validation_fn,lr,out,name):
    opt=torch.optim.AdamW(module.parameters(),lr=lr,weight_decay=.01)
    history=[];best=float('inf');best_state=None;best_epoch=0;started=time.monotonic()
    for epoch in range(401):
        if epoch:
            opt.zero_grad();loss=train_fn();loss.backward();nn.utils.clip_grad_norm_(module.parameters(),1);opt.step()
        with torch.no_grad():tl=float(train_fn());vl=float(validation_fn())
        if vl<best-1e-5:best,best_epoch,best_state=vl,epoch,copy.deepcopy(module.state_dict())
        history.append({'epoch':epoch,'trainLoss':tl,'validationLoss':vl,'bestEpoch':best_epoch})
        path=out/f'{name}-recovery.pt';temp=path.with_suffix('.tmp')
        torch.save({'epoch':epoch,'state':module.state_dict(),'optimizer':opt.state_dict(),'best':best_state,'bestEpoch':best_epoch,'history':history},temp);os.replace(temp,path)
        if epoch%50==0:print(name,epoch,round(tl,6),round(vl,6),flush=True)
        if STOP:raise RuntimeError('Interrupted; recovery saved. No test was opened.')
        if epoch-best_epoch>=60:break
    module.load_state_dict(best_state);save(out/f'{name}-history.json',history)
    return {'bestEpoch':best_epoch,'completedEpochs':history[-1]['epoch'],'bestValidationLoss':best,'elapsedSeconds':time.monotonic()-started}

def choose_mix(original,candidate,y,mask,cohorts):
    selections={};base_yes=original>=0
    def correct(p,j,name=None):
        keep=mask[:,j] if name is None else mask[:,j]&torch.tensor([c==name for c in cohorts])
        return int(((p[:,j]>=0)==(y[:,j]==1))[keep].sum())
    for j,axis in enumerate(AXES):
        choices=[]
        for alpha in (0.,.25,.5,.75,1.):
            mixed=original*(1-alpha)+candidate*alpha
            counts={name:correct(mixed,j,name) for name in ('legacy-validation','v8-validation','new-validation')}
            eligible=all(counts[name]>=correct(original,j,name) for name in ('legacy-validation','v8-validation'))
            loss=float(masked_loss(mixed[:,j:j+1],y[:,j:j+1],mask[:,j:j+1]))
            choices.append({'alpha':alpha,'counts':counts,'totalCorrect':correct(mixed,j),'balancedBCE':loss,'eligible':eligible})
        best=min((c for c in choices if c['eligible']),key=lambda c:(-c['counts']['new-validation'],-c['totalCorrect'],c['balancedBCE'],c['alpha']))
        selections[axis]={**best,'choices':choices}
    return selections

def choose_gate(scores,truth,mask,cohorts):
    scores=np.asarray(scores);truth=np.asarray(truth,dtype=bool);mask=np.asarray(mask,dtype=bool)
    legacy=np.array([c=='legacy-validation' for c in cohorts]);result={}
    for j,a in enumerate(AXES):
        obs=mask[:,j]&truth[:,j];unobs=mask[:,j]&~truth[:,j];oldobs=obs&legacy
        assert obs.any() and unobs.any() and oldobs.any()
        choices=[]
        for threshold in (.01,.025,.05,.1,.2,.3,.5,.7):
            accepted=scores[:,j]>=threshold
            coverage=float(accepted[obs].mean());oldcoverage=float(accepted[oldobs].mean());reject=float((~accepted[unobs]).mean())
            deficit=max(0,.98-coverage,.98-oldcoverage,.9-reject)
            choices.append({'threshold':threshold,'coverage':coverage,'legacyCoverage':oldcoverage,'rejectRate':reject,'maxDeficit':deficit,'goalMet':deficit==0})
        eligible=[c for c in choices if c['goalMet']]
        if eligible:best=min(eligible,key=lambda c:(-c['rejectRate'],-c['coverage'],c['threshold']))
        else:best=min(choices,key=lambda c:(c['maxDeficit'],-c['rejectRate'],-c['coverage'],c['threshold']))
        result[a]={**best,'choices':choices}
    return result

def fit():
    core.set_seed(20261016);out=BASE/'training/run1';out.mkdir(parents=True,exist_ok=False)
    path=BASE/'dataset/trainval.json';data=read(path)
    assert all(s['split'] in ('train','validation') for s in data['samples'])
    sources={str(p.relative_to(ROOT)):sha(p) for p in Path(__file__).parent.glob('*.py')}
    dependencies=[ROOT/'experiments/web-vision-classifiers-v8/common.py',ROOT/'experiments/web-vision-classifiers-v7/train.py',ROOT/'experiments/web-vision-classifiers-v2/training/core.py']
    save(out/'pre-fit.json',{'at':now(),'manifest':record(path),'protocol':record(Path(__file__).parent/'README.md'),'sources':sources,
                           'dependencies':{str(p.relative_to(ROOT)):sha(p) for p in dependencies},'v7Checkpoint':record(V7/'v7-selected.pt'),'v8Checkpoint':record(V8/'training/run1/v8-selected.pt')})
    base=load_v7();model=Comparison(base).eval();frozen={k:v.clone() for k,v in base.state_dict().items()}
    train=[(s,'full',a) for s in data['samples'] if s['split']=='train' for a in (0,1)]
    valid=[(s,'full',0) for s in data['samples'] if s['split']=='validation']
    assert len(train)==432 and len(valid)==88
    x,old_logits,tp=old.extract(base,train);vx,original,vp=old.extract(base,valid)
    y,mask=targets(train);vy,vm=targets(valid)
    legacy=torch.tensor([s['cohort']=='legacy-train' for s,_,_ in train]);new=~legacy
    vlegacy=torch.tensor([s['cohort']=='legacy-validation' for s,_,_ in valid]);vnew=~vlegacy
    cohorts=[s['cohort'] for s,_,_ in valid];candidates=[]
    for lam in (.2,2.):
        name=f'behavior-{lam}';head=behavior_head(base).eval()
        def train_loss():
            p=head(x)
            return masked_loss(p[new],y[new],mask[new])+masked_loss(p[legacy],y[legacy],mask[legacy])+lam*F.mse_loss(p[legacy],old_logits[legacy])
        def validation_loss():
            p=head(vx)
            return .5*masked_loss(p[vnew],vy[vnew],vm[vnew])+.5*masked_loss(p[vlegacy],vy[vlegacy],vm[vlegacy])
        history=loop(head,train_loss,validation_loss,.0003,out,name)
        with torch.no_grad():logits=head(vx)
        choice=choose_mix(original,logits,vy,vm,cohorts)
        ranking=(-sum(c['counts']['new-validation'] for c in choice.values()),-sum(c['totalCorrect'] for c in choice.values()),
                 sum(c['balancedBCE'] for c in choice.values()),sum(c['alpha'] for c in choice.values()),-lam)
        checkpoint=out/f'{name}-selected.pt';torch.save(head.state_dict(),checkpoint)
        candidates.append({'name':name,'lambda':lam,'history':history,'mix':choice,'ranking':ranking,'checkpoint':record(checkpoint)})
    chosen=min(candidates,key=lambda c:c['ranking'])
    model.head.load_state_dict(torch.load(chosen['checkpoint']['path'],map_location='cpu',weights_only=True))
    model.alpha.copy_(torch.tensor([chosen['mix'][a]['alpha'] for a in AXES]))
    gy,gm=targets(train,True);gvy,gvm=targets(valid,True)
    assert gm.all() and gvm.all()
    mean=x.mean(0);scale=x.std(0,unbiased=False).clamp_min(1e-3);gx=(x-mean)/scale;gvx=(vx-mean)/scale
    gate=nn.Linear(1280,5);nn.init.zeros_(gate.weight);nn.init.zeros_(gate.bias)
    gate_history=loop(gate,lambda:masked_loss(gate(gx),gy,gm),lambda:masked_loss(gate(gvx),gvy,gvm),.003,out,'visibility')
    with torch.no_grad():
        model.gate.weight.copy_(gate.weight/scale);model.gate.bias.copy_(gate.bias-(gate.weight*mean/scale).sum(1))
        assert torch.allclose(model.gate(vx),gate(gvx),atol=.001,rtol=.001)
        gate_scores=torch.sigmoid(model.gate(vx)).numpy()
    choices=choose_gate(gate_scores,gvy.numpy(),gvm.numpy(),cohorts);thresholds={a:v['threshold'] for a,v in choices.items()}
    assert all(torch.equal(v,base.state_dict()[k]) for k,v in frozen.items())
    model.eval().requires_grad_(False);checkpoint=out/'v9-selected.pt'
    torch.save({'state_dict':model.state_dict(),'axes':AXES,'gateThresholds':thresholds},checkpoint)
    onnx_path=out/'v9-selected.onnx';reference=tensor(valid[0][0])[None]
    torch.onnx.export(model,reference,str(onnx_path),input_names=['images'],output_names=['logits'],opset_version=17,dynamo=False,do_constant_folding=True)
    onnx.checker.check_model(onnx.load(str(onnx_path)));session=core.session(onnx_path);parity=[]
    for s,view,a in valid:
        input=tensor(s,view,a)[None]
        with torch.no_grad():p=model(input).numpy()[0]
        q=session.run(['logits'],{'images':input.numpy()})[0][0]
        assert np.allclose(p,q,atol=.001,rtol=.001)
        assert predict(p[15:20],p[20:],thresholds)==predict(q[15:20],q[20:],thresholds)
        parity.append({'sampleId':s['sampleId'],'maxAbsoluteError':float(abs(p-q).max())})
    save(out/'feature-provenance.json',{'train':tp,'validation':vp,'originalTrainPhotos':216,'trainFeatureRows':432,'cropApplied':False})
    save(out/'selection.json',{'selectedAt':now(),'modelId':'v9-full-independent-visibility','axes':AXES,'candidates':candidates,
                              'selectedCandidate':chosen['name'],'alpha':dict(zip(AXES,model.alpha.tolist())),
                              'gateHistory':gate_history,'gateChoices':choices,'gateThresholds':thresholds,
                              'checkpoint':record(checkpoint),'onnx':record(onnx_path),'manifest':record(path),
                              'baselineFrozen':True,'validationParity':parity,'parameters':sum(p.numel() for p in model.parameters())})
    print('SELECTED',chosen['name'],'alpha',model.alpha.tolist(),'gate',thresholds,flush=True)

def decisions(full,roi,v9thresholds,v8thresholds):
    return {'v7-full':predict(full[:5]),'v8-roi-gate':old_predict(roi[5:10],roi[10:15],v8thresholds),
            'v8-roi':predict(roi[5:10]),'v8-full':predict(full[5:10]),
            'v9-full':predict(full[15:20]),'v9-full-gate':predict(full[15:20],full[20:25],v9thresholds)}

def evaluate():
    out=BASE/'evaluation';out.mkdir(parents=True,exist_ok=False)
    selection_path=BASE/'training/run1/selection.json';selection=read(selection_path)
    assert sha(selection['onnx']['path'])==selection['onnx']['sha256']
    data_path=BASE/'dataset/evaluation.json';data=read(data_path)
    session=core.session(selection['onnx']['path']);v8=read(V8/'training/run1/selection.json');reference=core.session(v8['onnx']['path'])
    rows=[]
    for index,s in enumerate(data['samples']):
        full=tensor(s)[None].numpy();roi=tensor(s,'roi')[None].numpy()
        pf=session.run(['logits'],{'images':full})[0][0];pr=session.run(['logits'],{'images':roi})[0][0]
        oldfull=reference.run(['logits'],{'images':full})[0][0];oldroi=reference.run(['logits'],{'images':roi})[0][0]
        assert np.allclose(pf[:15],oldfull,atol=.001,rtol=.001) and np.allclose(pr[:15],oldroi,atol=.001,rtol=.001)
        ps=decisions(pf,pr,selection['gateThresholds'],v8['gateThresholds'])
        assert ps['v7-full']==predict(oldfull[:5]) and ps['v8-roi-gate']==old_predict(oldroi[5:10],oldroi[10:],v8['gateThresholds'])
        rows.append({**s,'fullLogits':pf.tolist(),'roiLogits':pr.tolist(),'predictions':ps,
                     'fullInputSha256':hashlib.sha256(full.tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(roi.tobytes()).hexdigest(),
                     'observableForVariant':{v:s['observable'] for v in VARIANTS}})
        if (index+1)%64==0:print('evaluated',index+1,flush=True)
    cohorts={};scenarios={}
    for c in dict.fromkeys(r['cohort'] for r in rows):
        group=[r for r in rows if r['cohort']==c]
        cohorts[c]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
    for scene in dict.fromkeys(r['scenario'] for r in rows if r['cohort']=='new-test'):
        group=[r for r in rows if r['cohort']=='new-test' and r['scenario']==scene]
        scenarios[scene]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
    save(out/'result.json',{'at':now(),'selection':record(selection_path),'dataset':record(data_path),'cohorts':cohorts,'scenarios':scenarios,'rows':rows,
                           'limitations':['Synthetic adult family-correlated photos; single-session labels.','Legacy/v8 exposed tests are regression diagnostics, not fresh quality tests.','Observability references original full frame for every pipeline.','No test-driven reselection.']})
    for c,d in cohorts.items():
        print(c)
        for v,m in d['metrics'].items():print(v,{a:f"{q['correct']}/{q['known']} hold{q['abstained']} reject{q['unobservableRejected']}/{q['unobservableTotal']}" for a,q in m.items()})

if __name__=='__main__':
    def stop(signum,frame):
        global STOP
        STOP=True
    signal.signal(signal.SIGINT,stop);signal.signal(signal.SIGTERM,stop)
    torch.set_num_threads(4);torch.set_num_interop_threads(1)
    p=argparse.ArgumentParser();p.add_argument('mode',choices=['fit','evaluate']);a=p.parse_args()
    fit() if a.mode=='fit' else evaluate()
