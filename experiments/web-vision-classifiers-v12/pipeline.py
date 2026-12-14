"""Replay-supervised repair; fresh test is opened only after fixed selection."""
import argparse,copy,os,signal,time
import onnx
from torch.nn import functional as F
from common import *
from model import Comparison,SpatialHead
from selection import choose_desk,choose_gate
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
  if (start+16)%128==0:print('features',start+16,'/',len(items),flush=True)
 return torch.from_numpy(np.concatenate(xs)),np.concatenate(ps),proof,expanded
def head(outputs,x,residual=False):
 h=SpatialHead(outputs,residual);h.mean.copy_(x.mean(0));h.scale.copy_(x.std(0,unbiased=False).clamp_min(.001));return h.eval()
def fit():
 core.set_seed(20261019);out=BASE/'training/run1';out.mkdir(parents=True,exist_ok=False);mp=BASE/'dataset/trainval.json';rp=BASE/'dataset/replay.json';data=read(mp)['samples'];train=[s for s in data if s['split']=='train'];valid=[s for s in data if s['split']=='validation'];replay=read(rp)['samples']
 assert len(train)==1024 and len(valid)==216 and len(replay)==520
 deps=[p for p in (ROOT/'experiments').rglob('*.py') if p.parent!=Path(__file__).parent and 'web-vision-classifiers-v12' not in p.parts]
 save(out/'pre-fit.json',{'at':now(),'protocol':record(Path(__file__).parent/'README.md'),'manifest':record(mp),'replay':record(rp),'replayUsedForGradientTraining':True,'sources':{str(p.relative_to(ROOT)):sha(p) for p in Path(__file__).parent.glob('*.py')},'dependencies':{str(p.relative_to(ROOT)):sha(p) for p in deps},'v11Selection':record(V11/'training/run1/selection.json'),'v11Checkpoint':record(V11/'training/run1/v11-selected.pt')})
 p11=read(V11/'training/run1/selection.json');p10=read(V10/'training/run1/selection.json');p9=read(V9/'training/run1/selection.json');model=Comparison().eval();frozen={k:v.clone() for k,v in model.prior.state_dict().items()}
 x,tp,tpv,expanded=extract(model,train,True);vx,vp,vpv,_=extract(model,valid);assert len(x)==1528
 new=torch.tensor([s['trainingRole']=='new' for s in expanded]);prior=torch.tensor([s['trainingRole']=='prior' for s in expanded]);rep=torch.tensor([s['trainingRole']=='replay' for s in expanded]);vnew=torch.tensor([s['cohort']=='v12-validation' for s in valid])
 assert [s['sampleId'] for s,k in zip(expanded,rep) if k]==[s['sampleId'] for s in replay]
 yy,mm=targets(expanded);vyy,vmm=targets(valid);y=torch.tensor(yy[:,4:5]);m=torch.tensor(mm[:,4:5]);vy=torch.tensor(vyy[:,4:5]);vm=torch.tensor(vmm[:,4:5])
 old=baseline(tp,p11,p10);vold=baseline(vp,p11,p10);b=torch.from_numpy(old[:,4:5]);vb=torch.from_numpy(vold[:,4:5]);protected=m&((b>=0)==(y==1))&(~new[:,None]);weights=torch.where(m&((b>=0)!=(y==1))&rep[:,None],8.,1.)
 initial=head(1,x,True);candidates=[]
 for lam in (.01,.1):
  h=copy.deepcopy(initial);name=f'desk-{lam}'
  def train_loss():
   delta=h(x);z=b+delta
   return masked_loss(z[new],y[new],m[new])+masked_loss(z[prior],y[prior],m[prior])+2*masked_loss(z[rep],y[rep],m[rep],weights[rep])+lam*F.smooth_l1_loss(delta[protected],torch.zeros_like(delta[protected]))
  def val_loss():
   z=vb+h(vx);return .5*masked_loss(z[vnew],vy[vnew],vm[vnew])+.5*masked_loss(z[~vnew],vy[~vnew],vm[~vnew])
  history=loop(h,train_loss,val_loss,out,name);path=out/f'{name}-selected.pt';torch.save(h.state_dict(),path)
  with torch.no_grad():vd=h(vx).numpy().tolist();rd=h(x[rep]).numpy().tolist()
  candidates.append({'name':name,'lambda':lam,'history':history,'checkpoint':record(path),'validationDelta':vd,'replayDelta':rd})
 gy,gm=targets(expanded,True);gvy,gvm=targets(valid,True);gy=torch.tensor(gy[:,[2,4]]);gm=torch.tensor(gm[:,[2,4]]);gvy=torch.tensor(gvy[:,[2,4]]);gvm=torch.tensor(gvm[:,[2,4]])
 oldobs=torch.from_numpy(previous_gate(tp,p11,p10)[:,[2,4]]);gw=torch.where(gm&(oldobs!=(gy==1))&rep[:,None],8.,1.);g=head(2,x)
 gh=loop(g,lambda:masked_loss(g(x)[new],gy[new],gm[new])+masked_loss(g(x)[prior],gy[prior],gm[prior])+2*masked_loss(g(x)[rep],gy[rep],gm[rep],gw[rep]),lambda:.5*masked_loss(g(vx)[vnew],gvy[vnew],gvm[vnew])+.5*masked_loss(g(vx)[~vnew],gvy[~vnew],gvm[~vnew]),out,'visibility')
 model.visibility.load_state_dict(g.state_dict());save(out/'epochs-completed.json',{'at':now(),'candidates':candidates,'gateHistory':gh,'freshTestOpened':False,'replayGradientTraining':True})
 desk=choose_desk(candidates,vold,old[rep.numpy()],valid,replay);chosen=next(c for c in candidates if c['name']==desk['candidate']);model.desk.load_state_dict(torch.load(chosen['checkpoint']['path'],map_location='cpu',weights_only=True))
 with torch.no_grad():gate=choose_gate(g(vx).numpy(),g(x[rep]).numpy(),previous_gate_scores(vp,p11,p10),previous_gate_scores(tp[rep.numpy()],p11,p10),valid,replay)
 assert all(torch.equal(v,model.prior.state_dict()[k]) for k,v in frozen.items());model.eval().requires_grad_(False);checkpoint=out/'v12-selected.pt';torch.save({'state_dict':model.state_dict()},checkpoint);export=out/'v12-selected.onnx'
 sample=valid[0];torch.onnx.export(model,(tensor(sample)[None],tensor(sample,'roi')[None]),str(export),input_names=['images','details'],output_names=['logits'],opset_version=17,dynamo=False,do_constant_folding=True);onnx.checker.check_model(onnx.load(str(export)))
 session=core.session(export);ref=core.session(p11['onnx']['path']);policy={'desk':desk,'gate':gate};parity=[]
 for s in valid:
  f=tensor(s)[None];r=tensor(s,'roi')[None]
  with torch.no_grad():p=model(f,r).numpy()[0]
  q=session.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0];oldp=ref.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0]
  assert np.allclose(p,q,atol=.001,rtol=.001) and np.allclose(q[:53],oldp,atol=.001,rtol=.001) and decisions(p,policy,p11,p10,p9)==decisions(q,policy,p11,p10,p9)
  parity.append({'sampleId':s['sampleId'],'maxAbsoluteError':float(abs(p-q).max()),'oldPathMaxError':float(abs(q[:53]-oldp).max())})
 harddesk=[s['sampleId'] for s,w in zip(expanded,weights[:,0]) if w==8];hardgate={a:[s['sampleId'] for s,w in zip(expanded,gw[:,k]) if w==8] for k,a in enumerate(('phone_interaction','desk_resting'))}
 save(out/'feature-provenance.json',{'train':tpv,'validation':vpv,'gradientOriginalPhotos':1024,'gradientFeatureRows':1528,'replayGradientPhotos':520,'replayMistakeWeight':8,'hardReplayDesk':harddesk,'hardReplayVisibility':hardgate,'freshTestOpened':False})
 save(out/'selection.json',{'selectedAt':now(),'modelId':'v12-replay-protected','desk':desk,'gate':gate,'candidates':candidates,'gateHistory':gh,'checkpoint':record(checkpoint),'onnx':record(export),'manifest':record(mp),'replay':record(rp),'baselineFrozen':True,'validationParity':parity,'parameters':sum(p.numel() for p in model.parameters()),'replayUsedForGradientTraining':True,'freshTestUsedForSelection':False})
 print('SELECTED',desk['candidate'],desk['alpha'],desk['counts'],{a:(v['mode'],v['threshold'],v['errors']) for a,v in gate.items()},flush=True)

def evaluate():
 out=BASE/'evaluation';out.mkdir(parents=True,exist_ok=False);sp=BASE/'training/run1/selection.json';sel=read(sp);assert sha(sel['onnx']['path'])==sel['onnx']['sha256'];session=core.session(sel['onnx']['path'])
 p11=read(V11/'training/run1/selection.json');p10=read(V10/'training/run1/selection.json');p9=read(V9/'training/run1/selection.json');ref=core.session(p11['onnx']['path']);dp=BASE/'dataset/evaluation.json';samples=read(dp)['samples'];assert len(samples)==584 and all(s['split']=='test' for s in samples[:64]);rows=[];opened=now()
 for i,s in enumerate(samples):
  f=tensor(s)[None].numpy();r=tensor(s,'roi')[None].numpy();start=time.monotonic();p=session.run(['logits'],{'images':f,'details':r})[0][0];elapsed=time.monotonic()-start;old=ref.run(['logits'],{'images':f,'details':r})[0][0];assert np.allclose(p[:53],old,atol=.001,rtol=.001)
  rows.append({**s,'logits':p.tolist(),'fullInputSha256':hashlib.sha256(f.tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(r.tobytes()).hexdigest(),'predictions':decisions(p,sel,p11,p10,p9),'observableForVariant':{v:s['observable'] for v in VARIANTS},'comparisonGraphSeconds':elapsed})
  if (i+1)%64==0:print('evaluated',i+1,flush=True)
 cohorts={};scenarios={}
 for key,target in [('cohort',cohorts),('scenario',scenarios)]:
  for name in dict.fromkeys(r[key] for r in rows if key=='cohort' or r['cohort']=='new-test'):
   group=[r for r in rows if r[key]==name and (key=='cohort' or r['cohort']=='new-test')];target[name]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
 save(out/'result.json',{'at':now(),'freshTestOpenedAt':opened,'selection':record(sp),'dataset':record(dp),'cohorts':cohorts,'scenarios':scenarios,'rows':rows,'limitations':['Past520 used for gradient replay and selection, not independent test.','Fresh64 synthetic adult photos in4families; single-agent intent-aware pixel labels.','No fresh-test-driven reselection.']})
 for name,c in cohorts.items():
  print(name)
  for v in ('v11-spatial-gate','v12-replay-gate'):print(v,{a:f"{m['correct']}/{m['known']} H{m['abstained']} reject{m['unobservableRejected']}/{m['unobservableTotal']}" for a,m in c['metrics'][v].items()})

if __name__=='__main__':
 def stop(signum,frame):
  global STOP
  STOP=True
 signal.signal(signal.SIGINT,stop);signal.signal(signal.SIGTERM,stop);torch.set_num_threads(4);torch.set_num_interop_threads(1)
 p=argparse.ArgumentParser();p.add_argument('mode',choices=['fit','evaluate']);a=p.parse_args();fit() if a.mode=='fit' else evaluate()
