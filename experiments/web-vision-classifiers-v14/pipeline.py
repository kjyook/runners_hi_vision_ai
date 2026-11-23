"""Replay-supervised repair; fresh test is opened only after fixed selection."""
import argparse,copy,os,signal,time
import onnx
from torch.nn import functional as F
from common import *
from model import Comparison,SharedVisibility,RegionalVisibility
from selection import choose
STOP=False
def masked_loss(p,y,m,w=None):
 loss=F.binary_cross_entropy_with_logits(p,y,reduction='none');w=torch.ones_like(loss) if w is None else w;axes=[]
 for j in range(y.shape[1]):
  classes=[]
  for value in (0,1):
   keep=m[:,j]&(y[:,j]==value)
   if keep.any():classes.append((loss[keep,j]*w[keep,j]).sum()/w[keep,j].sum())
  if classes:axes.append(torch.stack(classes).mean())
 if not axes:raise ValueError('No known labels')
 return torch.stack(axes).mean()
def loop(module,train_fn,val_fn,out,name):
 optimizer=torch.optim.AdamW(module.parameters(),lr=.001,weight_decay=.01);best=float('inf');best_epoch=0;state=None;history=[];start=time.monotonic()
 for epoch in range(601):
  if epoch:optimizer.zero_grad();loss=train_fn();loss.backward();nn.utils.clip_grad_norm_(module.parameters(),1);optimizer.step()
  with torch.no_grad():tl=float(train_fn());vl=float(val_fn())
  if vl<best-1e-5:best,best_epoch,state=vl,epoch,copy.deepcopy(module.state_dict())
  history.append({'epoch':epoch,'trainLoss':tl,'validationLoss':vl,'bestEpoch':best_epoch})
  p=out/f'{name}-recovery.pt';tmp=p.with_suffix('.tmp');torch.save({'epoch':epoch,'state':module.state_dict(),'optimizer':optimizer.state_dict(),'best':state,'bestEpoch':best_epoch,'history':history},tmp);os.replace(tmp,p)
  if epoch%50==0:print(name,epoch,round(tl,6),round(vl,6),flush=True)
  if STOP:raise RuntimeError('Interrupted; completed epoch recovery retained, fresh test unopened')
  if epoch-best_epoch>=100:break
 module.load_state_dict(state);save(out/f'{name}-history.json',history)
 return {'bestEpoch':best_epoch,'completedEpochs':history[-1]['epoch'],'bestValidationLoss':best,'epochLoopSeconds':time.monotonic()-start}
def extract(model,samples,training=False):
 items=[(s,a) for s in samples for a in ((0,1) if training and s['trainingRole']!='replay' else (0,))];xs=[];ps=[];proof=[];expanded=[]
 for start in range(0,len(items),16):
  batch=items[start:start+16];f=torch.stack([tensor(s,'full',a) for s,a in batch]);r=torch.stack([tensor(s,'roi',a) for s,a in batch])
  with torch.inference_mode():x,p=model.prior.feature_outputs(f,r)
  xs.append(x.numpy().copy());ps.append(p.numpy().copy())
  for (s,a),fi,ri in zip(batch,f,r):
   expanded.append(s);proof.append({'sampleId':s['sampleId'],'split':s['split'],'trainingRole':s.get('trainingRole'),'augmentation':a,'fullInputSha256':hashlib.sha256(fi.numpy().tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(ri.numpy().tobytes()).hexdigest()})
  if (start+16)%128==0:print('features',min(start+16,len(items)),'/',len(items),flush=True)
 return torch.from_numpy(np.concatenate(xs)),np.concatenate(ps),proof,expanded
def behavior(p,p12,p11,p10):
 z=previous.previous.baseline(p,p11,p10);z[:,4]+=np.float32(p12['desk']['alpha'])*p[:,53];return z>=0
def fit():
 core.set_seed(20261021);out=BASE/'training/run1';out.mkdir(parents=True,exist_ok=False);mp=BASE/'dataset/trainval.json';rp=BASE/'dataset/replay.json';data=read(mp)['samples'];train=[s for s in data if s['split']=='train'];valid=[s for s in data if s['split']=='validation'];replay=read(rp)['samples']
 assert len(train)==1344 and len(valid)==280 and len(replay)==648
 deps=[p for p in (ROOT/'experiments').rglob('*.py') if 'web-vision-classifiers-v14' not in p.parts]
 save(out/'pre-fit.json',{'at':now(),'protocol':record(Path(__file__).parent/'README.md'),'manifest':record(mp),'replay':record(rp),'replayUsedForGradientTraining':True,'sources':{str(p.relative_to(ROOT)):sha(p) for p in Path(__file__).parent.glob('*.py')},'dependencies':{str(p.relative_to(ROOT)):sha(p) for p in deps},'v13Selection':record(V13/'training/run1/selection.json'),'v13Checkpoint':record(V13/'training/run1/v13-selected.pt')})
 p13=read(V13/'training/run1/selection.json');p12=read(V12/'training/run1/selection.json');p11=read(V11/'training/run1/selection.json');p10=read(V10/'training/run1/selection.json');p9=read(V9/'training/run1/selection.json');model=Comparison().eval();frozen={k:v.clone() for k,v in model.prior.state_dict().items()}
 x,tp,tpv,expanded=extract(model,train,True);vx,vp,vpv,_=extract(model,valid);assert len(x)==2040
 new=torch.tensor([s['trainingRole']=='new' for s in expanded]);prior=torch.tensor([s['trainingRole']=='prior' for s in expanded]);rep=torch.tensor([s['trainingRole']=='replay' for s in expanded]);vnew=torch.tensor([s['cohort']=='v14-validation' for s in valid])
 assert [s['sampleId'] for s,k in zip(expanded,rep) if k]==[s['sampleId'] for s in replay]
 yy,mm=targets(expanded,True);vyy,vmm=targets(valid,True);y=torch.tensor(yy[:,GATE_AXES]);m=torch.tensor(mm[:,GATE_AXES]);vy=torch.tensor(vyy[:,GATE_AXES]);vm=torch.tensor(vmm[:,GATE_AXES]);old=gate_scores(tp,p13,p12,p11,p10);vold=gate_scores(vp,p13,p12,p11,p10)
 weights=torch.where(m&((torch.from_numpy(old[:,GATE_AXES])>=0)!=(y==1))&rep[:,None],8.,1.);candidates={}
 for name,cls in [('shared',SharedVisibility),('regional',RegionalVisibility)]:
  core.set_seed(20261021);h=cls().eval();h.normalize_from(x)
  def train_loss():
   z=h(x);return masked_loss(z[new],y[new],m[new])+masked_loss(z[prior],y[prior],m[prior])+2*masked_loss(z[rep],y[rep],m[rep],weights[rep])
  def val_loss():
   z=h(vx);return .5*masked_loss(z[vnew],vy[vnew],vm[vnew])+.5*masked_loss(z[~vnew],vy[~vnew],vm[~vnew])
  history=loop(h,train_loss,val_loss,out,name);path=out/f'{name}-selected.pt';torch.save(h.state_dict(),path);getattr(model,name).load_state_dict(h.state_dict())
  with torch.no_grad():v=h(vx).numpy().tolist();r=h(x[rep]).numpy().tolist()
  candidates[name]={'history':history,'checkpoint':record(path),'validation':v,'replay':r}
 save(out/'epochs-completed.json',{'at':now(),'candidates':candidates,'freshTestOpened':False,'replayGradientTraining':True})
 gate=choose(candidates,vold,old[rep.numpy()],behavior(vp,p12,p11,p10),behavior(tp[rep.numpy()],p12,p11,p10),valid,replay)
 assert all(torch.equal(v,model.prior.state_dict()[k]) for k,v in frozen.items());model.eval().requires_grad_(False);checkpoint=out/'v14-selected.pt';torch.save({'state_dict':model.state_dict()},checkpoint);export=out/'v14-selected.onnx'
 sample=valid[0];torch.onnx.export(model,(tensor(sample)[None],tensor(sample,'roi')[None]),str(export),input_names=['images','details'],output_names=['logits'],opset_version=17,dynamo=False,do_constant_folding=True);onnx.checker.check_model(onnx.load(str(export)))
 session=core.session(export);ref=core.session(p13['onnx']['path']);policy={'gate':gate};parity=[]
 for s in valid:
  f=tensor(s)[None];r=tensor(s,'roi')[None]
  with torch.no_grad():p=model(f,r).numpy()[0]
  q=session.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0];oldp=ref.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0]
  assert np.allclose(p,q,atol=.001,rtol=.001) and np.allclose(q[:62],oldp,atol=.001,rtol=.001) and decisions(p,policy,p13,p12,p11,p10,p9)==decisions(q,policy,p13,p12,p11,p10,p9)
  parity.append({'sampleId':s['sampleId'],'maxAbsoluteError':float(abs(p-q).max()),'oldPathMaxError':float(abs(q[:62]-oldp).max())})
 hard={AXES[j]:[s['sampleId'] for s,w in zip(expanded,weights[:,k]) if w==8] for k,j in enumerate(GATE_AXES)}
 save(out/'feature-provenance.json',{'train':tpv,'validation':vpv,'gradientOriginalPhotos':1344,'gradientFeatureRows':2040,'replayGradientPhotos':648,'replayMistakeWeight':8,'hardReplayVisibility':hard,'freshTestOpened':False})
 save(out/'selection.json',{'selectedAt':now(),'modelId':'v14-visibility-protected','gate':gate,'candidates':candidates,'checkpoint':record(checkpoint),'onnx':record(export),'manifest':record(mp),'replay':record(rp),'baselineFrozen':True,'validationParity':parity,'parameters':sum(p.numel() for p in model.parameters()),'replayUsedForGradientTraining':True,'freshTestUsedForSelection':False})
 print('SELECTED',{a:(v['candidate'],v['mode'],v['threshold'],v['errors']) for a,v in gate.items()},flush=True)

def evaluate():
 out=BASE/'evaluation';out.mkdir(parents=True,exist_ok=False);sp=BASE/'training/run1/selection.json';sel=read(sp);assert sha(sel['onnx']['path'])==sel['onnx']['sha256'];session=core.session(sel['onnx']['path'])
 p13=read(V13/'training/run1/selection.json');p12=read(V12/'training/run1/selection.json');p11=read(V11/'training/run1/selection.json');p10=read(V10/'training/run1/selection.json');p9=read(V9/'training/run1/selection.json');ref=core.session(p13['onnx']['path']);dp=BASE/'dataset/evaluation.json';samples=read(dp)['samples'];assert len(samples)==712 and all(s['split']=='test' for s in samples[:64]);rows=[];opened=now()
 for i,s in enumerate(samples):
  f=tensor(s)[None].numpy();r=tensor(s,'roi')[None].numpy();start=time.monotonic();p=session.run(['logits'],{'images':f,'details':r})[0][0];elapsed=time.monotonic()-start;old=ref.run(['logits'],{'images':f,'details':r})[0][0];assert np.allclose(p[:62],old,atol=.001,rtol=.001)
  rows.append({**s,'logits':p.tolist(),'fullInputSha256':hashlib.sha256(f.tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(r.tobytes()).hexdigest(),'predictions':decisions(p,sel,p13,p12,p11,p10,p9),'observableForVariant':{v:s['observable'] for v in VARIANTS},'comparisonGraphSeconds':elapsed})
  if (i+1)%64==0:print('evaluated',i+1,flush=True)
 cohorts={};scenarios={}
 for key,target in [('cohort',cohorts),('scenario',scenarios)]:
  for name in dict.fromkeys(r[key] for r in rows if key=='cohort' or r['cohort']=='new-test'):
   group=[r for r in rows if r[key]==name and (key=='cohort' or r['cohort']=='new-test')];target[name]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
 save(out/'result.json',{'at':now(),'freshTestOpenedAt':opened,'selection':record(sp),'dataset':record(dp),'cohorts':cohorts,'scenarios':scenarios,'rows':rows,'limitations':['Past648 used for gradient replay and selection, not independent test.','Fresh64 synthetic adults in4families; single-agent intent-aware pixel labels.','No fresh-test-driven reselection.']})
 for name,c in cohorts.items():
  print(name)
  for v in ('v13-visibility-gate','v14-visibility-gate'):print(v,{a:f"{m['correct']}/{m['known']} H{m['abstained']} reject{m['unobservableRejected']}/{m['unobservableTotal']}" for a,m in c['metrics'][v].items()})

if __name__=='__main__':
 def stop(signum,frame):
  global STOP
  STOP=True
 signal.signal(signal.SIGINT,stop);signal.signal(signal.SIGTERM,stop);torch.set_num_threads(4);torch.set_num_interop_threads(1)
 p=argparse.ArgumentParser();p.add_argument('mode',choices=['fit','evaluate']);a=p.parse_args();fit() if a.mode=='fit' else evaluate()
