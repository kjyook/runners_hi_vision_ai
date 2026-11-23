"""Fit on train/validation, select on exposed compatibility, then open fresh test."""
import argparse,copy,os,signal,time
import onnx
from torch.nn import functional as F
from common import *
from model import Comparison,SpatialHead
from selection import choose_behavior,choose_gate
STOP=False

def masked_loss(p,y,m):
 loss=F.binary_cross_entropy_with_logits(p,y,reduction='none');values=[]
 for j in range(y.shape[1]):
  classes=[loss[keep,j].mean() for value in (0,1) if (keep:=m[:,j]&(y[:,j]==value)).any()]
  if classes:values.append(torch.stack(classes).mean())
 if not values:raise ValueError('No known labels')
 return torch.stack(values).mean()

def loop(module,train_fn,val_fn,out,name):
 optimizer=torch.optim.AdamW(module.parameters(),lr=.001,weight_decay=.01);history=[];best=float('inf');best_epoch=0;best_state=None;start=time.monotonic()
 for epoch in range(601):
  if epoch:
   optimizer.zero_grad();loss=train_fn();loss.backward();nn.utils.clip_grad_norm_(module.parameters(),1);optimizer.step()
  with torch.no_grad():tl=float(train_fn());vl=float(val_fn())
  if vl<best-1e-5:best,best_epoch,best_state=vl,epoch,copy.deepcopy(module.state_dict())
  history.append({'epoch':epoch,'trainLoss':tl,'validationLoss':vl,'bestEpoch':best_epoch})
  path=out/f'{name}-recovery.pt';temp=path.with_suffix('.tmp')
  torch.save({'epoch':epoch,'state':module.state_dict(),'optimizer':optimizer.state_dict(),'best':best_state,'bestEpoch':best_epoch,'history':history},temp);os.replace(temp,path)
  if epoch%50==0:print(name,epoch,round(tl,6),round(vl,6),flush=True)
  if STOP:raise RuntimeError('Interrupted; completed epoch recovery preserved, no fresh test opened')
  if epoch-best_epoch>=100:break
 module.load_state_dict(best_state);save(out/f'{name}-history.json',history)
 return {'bestEpoch':best_epoch,'completedEpochs':history[-1]['epoch'],'bestValidationLoss':best,'epochLoopSeconds':time.monotonic()-start}

def extract(model,samples,augment=False):
 xs=[];ps=[];proof=[];expanded=[];items=[(s,a) for s in samples for a in ((0,1) if augment else (0,))]
 for start in range(0,len(items),16):
  batch=items[start:start+16];f=torch.stack([tensor(s,'full',a) for s,a in batch]);r=torch.stack([tensor(s,'roi',a) for s,a in batch])
  with torch.inference_mode():x,p=model.prior.feature_outputs(f,r)
  xs.append(x.numpy().copy());ps.append(p.numpy().copy())
  for (s,a),fi,ri in zip(batch,f,r):
   expanded.append(s);proof.append({'sampleId':s['sampleId'],'split':s['split'],'augmentation':a,
     'fullInputSha256':hashlib.sha256(fi.numpy().tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(ri.numpy().tobytes()).hexdigest()})
  if (start+16)%128==0:print('features',start+16,'/',len(items),flush=True)
 return torch.from_numpy(np.concatenate(xs)),np.concatenate(ps),proof,expanded

def setup_head(outputs,x,residual=False):
 head=SpatialHead(outputs,residual);head.mean.copy_(x.mean(0));head.scale.copy_(x.std(0,unbiased=False).clamp_min(.001));return head.eval()

def fit():
 core.set_seed(20261018);out=BASE/'training/run1';out.mkdir(parents=True,exist_ok=False)
 manifest=BASE/'dataset/trainval.json';samples=read(manifest)['samples'];train=[s for s in samples if s['split']=='train'];valid=[s for s in samples if s['split']=='validation']
 assert len(train)==408 and len(valid)==184 and len(samples)==592
 deps=[ROOT/p for p in ('experiments/web-vision-classifiers-v10/common.py','experiments/web-vision-classifiers-v9/common.py','experiments/web-vision-classifiers-v8/common.py','experiments/web-vision-classifiers-v7/train.py','experiments/web-vision-classifiers-v2/training/core.py')]
 save(out/'pre-fit.json',{'at':now(),'protocol':record(Path(__file__).parent/'README.md'),'manifest':record(manifest),
  'sources':{str(p.relative_to(ROOT)):sha(p) for p in Path(__file__).parent.glob('*.py')},'dependencies':{str(p.relative_to(ROOT)):sha(p) for p in deps},
  'v10Selection':record(V10/'training/run1/selection.json'),'v10Checkpoint':record(V10/'training/run1/v10-selected.pt')})
 p10=read(V10/'training/run1/selection.json');p9=read(V9/'training/run1/selection.json');model=Comparison().eval();frozen={k:v.clone() for k,v in model.prior.state_dict().items()}
 x,tpred,tp,expanded=extract(model,train,True);vx,vpred,vp,_=extract(model,valid);assert len(x)==816
 yy,mm=targets(expanded);vyy,vmm=targets(valid);y=torch.tensor(yy[:,3:5]);m=torch.tensor(mm[:,3:5]);vy=torch.tensor(vyy[:,3:5]);vm=torch.tensor(vmm[:,3:5])
 base=torch.from_numpy(v10_behavior(tpred,p10)[:,3:5]);vbase=torch.from_numpy(v10_behavior(vpred,p10)[:,3:5])
 new=torch.tensor([s['cohort']=='v11-train' for s in expanded]);vnew=torch.tensor([s['cohort']=='v11-validation' for s in valid]);candidates=[];initial_head=setup_head(2,x,True)
 for lam in (.05,.5):
  name=f'correction-{lam}';head=copy.deepcopy(initial_head)
  def train_loss():
   delta=head(x);p=base+delta
   return masked_loss(p[new],y[new],m[new])+masked_loss(p[~new],y[~new],m[~new])+lam*F.smooth_l1_loss(delta[~new][m[~new]],torch.zeros_like(delta[~new][m[~new]]))
  def val_loss():
   p=vbase+head(vx);return .5*masked_loss(p[vnew],vy[vnew],vm[vnew])+.5*masked_loss(p[~vnew],vy[~vnew],vm[~vnew])
  history=loop(head,train_loss,val_loss,out,name);path=out/f'{name}-selected.pt';torch.save(head.state_dict(),path)
  with torch.no_grad():delta=head(vx).numpy().tolist()
  candidates.append({'name':name,'lambda':lam,'history':history,'checkpoint':record(path),'validationDelta':delta})
 gy,gm=targets(expanded,True);gvy,gvm=targets(valid,True);assert gm.all() and gvm.all()
 gy=torch.tensor(gy);gm=torch.tensor(gm);gvy=torch.tensor(gvy);gvm=torch.tensor(gvm);gate=setup_head(5,x)
 gh=loop(gate,lambda:masked_loss(gate(x),gy,gm),lambda:.5*masked_loss(gate(vx)[vnew],gvy[vnew],gvm[vnew])+.5*masked_loss(gate(vx)[~vnew],gvy[~vnew],gvm[~vnew]),out,'visibility')
 model.visibility.load_state_dict(gate.state_dict());save(out/'epochs-completed.json',{'at':now(),'candidates':candidates,'gateHistory':gh,'compatibilityOpened':False})
 cpfile=BASE/'dataset/compatibility.json';opened=now();compat=read(cpfile)['samples'];assert len(compat)==456 and all(s['split']=='compatibility' for s in compat)
 cx,cpred,cp,_=extract(model,compat)
 for cand in candidates:
  head=SpatialHead(2,True);head.load_state_dict(torch.load(cand['checkpoint']['path'],map_location='cpu',weights_only=True))
  with torch.no_grad():cand['compatibilityDelta']=head(cx).numpy().tolist()
 behavior=choose_behavior(candidates,v10_behavior(vpred,p10),v10_behavior(cpred,p10),valid,compat)
 for a,head in [('reading_or_writing',model.reader),('desk_resting',model.rest)]:
  cand=next(c for c in candidates if c['name']==behavior[a]['candidate']);head.load_state_dict(torch.load(cand['checkpoint']['path'],map_location='cpu',weights_only=True))
 with torch.no_grad():gate_choices=choose_gate(gate(vx).numpy(),gate(cx).numpy(),vpred[:,41:46],cpred[:,41:46],valid,compat,p10)
 assert all(torch.equal(v,model.prior.state_dict()[k]) for k,v in frozen.items());model.eval().requires_grad_(False)
 checkpoint=out/'v11-selected.pt';torch.save({'state_dict':model.state_dict()},checkpoint);export=out/'v11-selected.onnx'
 sample=valid[0];torch.onnx.export(model,(tensor(sample)[None],tensor(sample,'roi')[None]),str(export),input_names=['images','details'],output_names=['logits'],opset_version=17,dynamo=False,do_constant_folding=True)
 onnx.checker.check_model(onnx.load(str(export)));session=core.session(export);reference=core.session(p10['onnx']['path']);parity=[];policy={'behavior':behavior,'gate':gate_choices}
 for s in valid:
  f=tensor(s)[None];r=tensor(s,'roi')[None]
  with torch.no_grad():p=model(f,r).numpy()[0]
  q=session.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0];old=reference.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0]
  assert np.allclose(p,q,atol=.001,rtol=.001) and np.allclose(q[:46],old,atol=.001,rtol=.001)
  assert decisions(p,policy,p10,p9)==decisions(q,policy,p10,p9)
  parity.append({'sampleId':s['sampleId'],'maxAbsoluteError':float(abs(p-q).max()),'oldPathMaxError':float(abs(q[:46]-old).max())})
 save(out/'feature-provenance.json',{'train':tp,'validation':vp,'compatibility':cp,'compatibilityOpenedAt':opened,'gradientPhotos':408,'gradientFeatureRows':816,'freshTestOpened':False,'views':['full','roi'],'spatialRows':{'top':[0,4],'bottom':[3,7]}})
 save(out/'selection.json',{'selectedAt':now(),'modelId':'v11-spatial-protected','candidates':candidates,'behavior':behavior,'gate':gate_choices,'gateHistory':gh,
  'checkpoint':record(checkpoint),'onnx':record(export),'manifest':record(manifest),'compatibility':record(cpfile),'baselineFrozen':True,'validationParity':parity,
  'parameters':sum(p.numel() for p in model.parameters()),'exposedCompatibilityUsedForSelection':True,'freshTestUsedForSelection':False})
 print('SELECTED', {a:(v['candidate'],v['alpha'],v['counts']) for a,v in behavior.items()}, {a:(v['mode'],v['threshold'],v['errors']) for a,v in gate_choices.items()},flush=True)

def evaluate():
 out=BASE/'evaluation';out.mkdir(parents=True,exist_ok=False);sp=BASE/'training/run1/selection.json';selection=read(sp)
 assert sha(selection['onnx']['path'])==selection['onnx']['sha256'];session=core.session(selection['onnx']['path'])
 p10=read(V10/'training/run1/selection.json');p9=read(V9/'training/run1/selection.json');reference=core.session(p10['onnx']['path']);dp=BASE/'dataset/evaluation.json';data=read(dp)['samples'];assert len(data)==520;rows=[]
 for i,s in enumerate(data):
  f=tensor(s)[None].numpy();r=tensor(s,'roi')[None].numpy();start=time.monotonic();p=session.run(['logits'],{'images':f,'details':r})[0][0];elapsed=time.monotonic()-start
  q=reference.run(['logits'],{'images':f,'details':r})[0][0];assert np.allclose(p[:46],q,atol=.001,rtol=.001)
  answer=decisions(p,selection,p10,p9)
  rows.append({**s,'logits':p.tolist(),'fullInputSha256':hashlib.sha256(f.tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(r.tobytes()).hexdigest(),
   'predictions':answer,'observableForVariant':{v:s['observable'] for v in VARIANTS},'comparisonGraphSeconds':elapsed})
  if (i+1)%64==0:print('evaluated',i+1,flush=True)
 cohorts={};scenarios={}
 for key,target in [('cohort',cohorts),('scenario',scenarios)]:
  for name in dict.fromkeys(r[key] for r in rows if key=='cohort' or r['cohort']=='new-test'):
   group=[r for r in rows if r[key]==name and (key=='cohort' or r['cohort']=='new-test')];target[name]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
 save(out/'result.json',{'at':now(),'selection':record(sp),'dataset':record(dp),'cohorts':cohorts,'scenarios':scenarios,'rows':rows,
  'limitations':['Exposed456 used for selection, not independent test.','Fresh64 synthetic adults in4families, single-agent pixel labels.','No test-driven reselection.']})
 for name,c in cohorts.items():
  print(name)
  for v,axes in c['metrics'].items():print(v,{a:f"{m['correct']}/{m['known']} H{m['abstained']} reject{m['unobservableRejected']}/{m['unobservableTotal']}" for a,m in axes.items()})

if __name__=='__main__':
 def stop(signum,frame):
  global STOP
  STOP=True
 signal.signal(signal.SIGINT,stop);signal.signal(signal.SIGTERM,stop);torch.set_num_threads(4);torch.set_num_interop_threads(1)
 parser=argparse.ArgumentParser();parser.add_argument('mode',choices=['fit','evaluate']);args=parser.parse_args();fit() if args.mode=='fit' else evaluate()
