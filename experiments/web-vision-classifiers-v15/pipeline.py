"""Explicit replay training with frozen legacy weights and an untouched final test."""
import argparse,copy,os,signal,time
import onnx
from torch.nn import functional as F
from common import *
from model import FrozenV14,FeatureHead,Comparison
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
def extract(model,samples,training=False):
 items=[(s,a) for s in samples for a in ((0,1) if training and s['trainingRole']!='replay' else (0,))];xs=[];ps=[];proof=[];expanded=[]
 for start in range(0,len(items),16):
  batch=items[start:start+16];f=torch.stack([tensor(s,'full',a) for s,a in batch]);r=torch.stack([tensor(s,'roi',a) for s,a in batch])
  with torch.inference_mode():x,p=model.feature_outputs(f,r)
  xs.append(x.numpy().copy());ps.append(p.numpy().copy())
  for (s,a),fi,ri in zip(batch,f,r):
   expanded.append(s);proof.append({'sampleId':s['sampleId'],'split':s['split'],'trainingRole':s.get('trainingRole'),'augmentation':a,'fullInputSha256':hashlib.sha256(fi.numpy().tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(ri.numpy().tobytes()).hexdigest()})
  if (start+16)%128==0:print('features',min(start+16,len(items)),'/',len(items),flush=True)
 return torch.from_numpy(np.concatenate(xs)),np.concatenate(ps),proof,expanded
def raw_behavior(p,p12,p11,p10):
 z=previous.previous.previous.baseline(p,p11,p10);z[:,4]+=np.float32(p12['desk']['alpha'])*p[:,53];return z
def fit_head(head,x,vx,y,m,vy,vm,offset,voffset,groups,weights,out,task,kind):
 new,prior,rep,vnew=groups;head.normalize_from(x);optimizer=torch.optim.AdamW(head.parameters(),lr=.001,weight_decay=.01)
 history=[];best=float('inf');best_epoch=0;best_state=None;states={};start=time.monotonic()
 def training():
  z=head(x)+offset
  return masked_loss(z[new],y[new],m[new])+masked_loss(z[prior],y[prior],m[prior])+2*masked_loss(z[rep],y[rep],m[rep],weights[rep])
 def validation():
  z=head(vx)+voffset
  return .5*masked_loss(z[vnew],vy[vnew],vm[vnew])+.5*masked_loss(z[~vnew],vy[~vnew],vm[~vnew])
 for epoch in range(601):
  if epoch:optimizer.zero_grad();loss=training();loss.backward();nn.utils.clip_grad_norm_(head.parameters(),1);optimizer.step()
  with torch.no_grad():tl=float(training());vl=float(validation())
  if vl<best-1e-5:best,best_epoch,best_state=vl,epoch,copy.deepcopy(head.state_dict())
  if epoch in (10,25,50,100,200,400,600):states[epoch]=copy.deepcopy(head.state_dict())
  history.append({'epoch':epoch,'trainLoss':tl,'validationLoss':vl,'bestEpoch':best_epoch})
  path=out/f'{task}-{kind}-recovery.pt';tmp=path.with_suffix('.tmp');torch.save({'epoch':epoch,'state':head.state_dict(),'optimizer':optimizer.state_dict(),'best':best_state,'bestEpoch':best_epoch,'history':history},tmp);os.replace(tmp,path)
  if epoch%100==0:print(task,kind,epoch,round(tl,6),round(vl,6),flush=True)
  if STOP:raise RuntimeError('Interrupted; completed epoch retained and fresh test unopened')
 states[best_epoch]=best_state;save(out/f'{task}-{kind}-history.json',history);candidates={}
 for epoch,state in sorted(states.items()):
  head.load_state_dict(state);key=f'{kind}-e{epoch}';path=out/f'{task}-{key}.pt';torch.save(state,path)
  with torch.no_grad():v=head(vx)[:,0].numpy().tolist();r=head(x[rep])[:,0].numpy().tolist()
  candidates[key]={'kind':kind,'epoch':epoch,'checkpoint':record(path),'validation':v,'replay':r}
 return candidates,{'completedEpochs':600,'bestEpoch':best_epoch,'bestValidationLoss':best,'epochLoopSeconds':time.monotonic()-start}
def fit():
 core.set_seed(20261022);out=BASE/'training/run1';out.mkdir(parents=True,exist_ok=False);mp=BASE/'dataset/trainval.json';rp=BASE/'dataset/replay.json';data=read(mp)['samples'];train=[s for s in data if s['split']=='train'];valid=[s for s in data if s['split']=='validation'];replay=read(rp)['samples']
 assert (len(train),len(valid),len(replay))==(1504,312,712)
 deps=[p for p in (ROOT/'experiments').rglob('*.py') if 'web-vision-classifiers-v15' not in p.parts]
 save(out/'pre-fit.json',{'at':now(),'protocol':record(Path(__file__).parent/'README.md'),'manifest':record(mp),'replay':record(rp),'replayUsedForGradientTraining':True,'sources':{str(p.relative_to(ROOT)):sha(p) for p in Path(__file__).parent.glob('*.py')},'dependencies':{str(p.relative_to(ROOT)):sha(p) for p in deps},'v14Selection':record(V14/'training/run1/selection.json'),'v14Checkpoint':record(V14/'training/run1/v14-selected.pt')})
 p14,p13,p12,p11,p10,p9=policies();base=FrozenV14().eval();frozen={k:v.clone() for k,v in base.state_dict().items()}
 x,tp,tpv,expanded=extract(base,train,True);vx,vp,vpv,_=extract(base,valid);assert x.shape==(2296,7680)
 new=torch.tensor([s['trainingRole']=='new' for s in expanded]);prior=torch.tensor([s['trainingRole']=='prior' for s in expanded]);rep=torch.tensor([s['trainingRole']=='replay' for s in expanded]);vnew=torch.tensor([s['cohort']=='v15-validation' for s in valid]);groups=(new,prior,rep,vnew)
 assert [s['sampleId'] for s,k in zip(expanded,rep) if k]==[s['sampleId'] for s in replay]
 by,bm=targets(expanded);vby,vbm=targets(valid);oy,om=targets(expanded,True);voy,vom=targets(valid,True)
 old=gate_scores(tp,p14,p13,p12,p11,p10);vold=gate_scores(vp,p14,p13,p12,p11,p10);raw=raw_behavior(tp,p12,p11,p10);vraw=raw_behavior(vp,p12,p11,p10)
 candidates={};histories={};hard={}
 for task,j in (('phone',2),('reading',3)):
  yy,mm,vyy,vmm=(oy,om,voy,vom) if task=='phone' else (by,bm,vby,vbm)
  y=torch.tensor(yy[:,j:j+1]);m=torch.tensor(mm[:,j:j+1]);vy=torch.tensor(vyy[:,j:j+1]);vm=torch.tensor(vmm[:,j:j+1]);orig=old[:,j] if task=='phone' else raw[:,j]
  weights=torch.where(m&((torch.from_numpy(orig[:,None])>=0)!=(y==1))&rep[:,None],8.,1.)
  offset=torch.zeros_like(y) if task=='phone' else torch.from_numpy(raw[:,3:4]);voffset=torch.zeros_like(vy) if task=='phone' else torch.from_numpy(vraw[:,3:4]);candidates[task]={}
  hard[task]=[s['sampleId'] for s,w in zip(expanded,weights[:,0]) if w==8]
  for kind,inputs in (('shared',5120),('spatial',7680)):
   core.set_seed(20261022);h=FeatureHead(inputs,task=='reading').eval();c,history=fit_head(h,x,vx,y,m,vy,vm,offset,voffset,groups,weights,out,task,kind);candidates[task].update(c);histories[f'{task}-{kind}']=history
 save(out/'epochs-completed.json',{'at':now(),'candidates':candidates,'histories':histories,'freshTestOpened':False,'replayGradientTraining':True})
 selected=choose(candidates,np.concatenate((vraw,raw[rep.numpy()])),np.concatenate((vold,old[rep.numpy()])),valid,replay)
 sizes={t:5120 if selected[t]['candidate']=='shared' else 7680 for t in ('phone','reading')};model=Comparison(sizes['phone'],sizes['reading'],base)
 for task in ('phone','reading'):
  if selected[task]['key']!='old':getattr(model,task).load_state_dict(torch.load(candidates[task][selected[task]['key']]['checkpoint']['path'],map_location='cpu',weights_only=True))
 assert all(torch.equal(v,base.state_dict()[k]) for k,v in frozen.items());model.eval().requires_grad_(False);checkpoint=out/'v15-selected.pt';torch.save({'state_dict':model.state_dict(),'headInputs':sizes},checkpoint);export=out/'v15-selected.onnx'
 sample=valid[0];torch.onnx.export(model,(tensor(sample)[None],tensor(sample,'roi')[None]),str(export),input_names=['images','details'],output_names=['logits'],opset_version=17,dynamo=False,do_constant_folding=True);onnx.checker.check_model(onnx.load(str(export)))
 session=core.session(export);ref=core.session(p14['onnx']['path']);parity=[]
 for s in valid:
  f=tensor(s)[None];r=tensor(s,'roi')[None]
  with torch.no_grad():p=model(f,r).numpy()[0]
  q=session.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0];oldp=ref.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0]
  assert np.allclose(p,q,atol=.001,rtol=.001) and np.allclose(q[:66],oldp,atol=.001,rtol=.001) and decisions(p,selected,p14,p13,p12,p11,p10,p9)==decisions(q,selected,p14,p13,p12,p11,p10,p9)
  parity.append({'sampleId':s['sampleId'],'maxAbsoluteError':float(abs(p-q).max()),'oldPathMaxError':float(abs(q[:66]-oldp).max())})
 save(out/'feature-provenance.json',{'train':tpv,'validation':vpv,'gradientOriginalPhotos':1504,'gradientFeatureRows':2296,'replayGradientPhotos':712,'replayMistakeWeight':8,'hardReplay':hard,'freshTestOpened':False})
 save(out/'selection.json',{'selectedAt':now(),'modelId':'v15-spatial-repair',**selected,'candidates':candidates,'histories':histories,'checkpoint':record(checkpoint),'onnx':record(export),'manifest':record(mp),'replay':record(rp),'baselineFrozen':True,'validationParity':parity,'parameters':sum(p.numel() for p in model.parameters()),'headInputs':sizes,'replayUsedForGradientTraining':True,'freshTestUsedForSelection':False})
 print('SELECTED',{a:{k:v[k] for k in ('candidate','epoch','mode','threshold','alpha','errors')} for a,v in selected.items()},flush=True)
def evaluate():
 out=BASE/'evaluation';out.mkdir(parents=True,exist_ok=False);sp=BASE/'training/run1/selection.json';sel=read(sp);assert sha(sel['onnx']['path'])==sel['onnx']['sha256'];session=core.session(sel['onnx']['path']);p14,p13,p12,p11,p10,p9=policies();ref=core.session(p14['onnx']['path']);dp=BASE/'dataset/evaluation.json';samples=read(dp)['samples'];assert len(samples)==776 and all(s['split']=='test' for s in samples[:64]);rows=[];opened=now()
 for i,s in enumerate(samples):
  f=tensor(s)[None].numpy();r=tensor(s,'roi')[None].numpy();start=time.monotonic();p=session.run(['logits'],{'images':f,'details':r})[0][0];elapsed=time.monotonic()-start;old=ref.run(['logits'],{'images':f,'details':r})[0][0];assert np.allclose(p[:66],old,atol=.001,rtol=.001)
  rows.append({**s,'logits':p.tolist(),'fullInputSha256':hashlib.sha256(f.tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(r.tobytes()).hexdigest(),'predictions':decisions(p,sel,p14,p13,p12,p11,p10,p9),'observableForVariant':{v:s['observable'] for v in VARIANTS},'comparisonGraphSeconds':elapsed})
  if (i+1)%64==0:print('evaluated',i+1,flush=True)
 cohorts={};scenarios={}
 for key,target in [('cohort',cohorts),('scenario',scenarios)]:
  for name in dict.fromkeys(r[key] for r in rows if key=='cohort' or r['cohort']=='new-test'):
   group=[r for r in rows if r[key]==name and (key=='cohort' or r['cohort']=='new-test')];target[name]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
 save(out/'result.json',{'at':now(),'freshTestOpenedAt':opened,'selection':record(sp),'dataset':record(dp),'cohorts':cohorts,'scenarios':scenarios,'rows':rows,'limitations':['Past712 used for gradient replay and selection, not independent test.','Fresh64 synthetic adults in4families; single-agent intent-aware pixel labels.','No fresh-test-driven reselection.']})
 for name,c in cohorts.items():
  print(name)
  for v in ('v14-visibility-gate','v15-spatial-repair'):print(v,{a:f"{m['correct']}/{m['known']} H{m['abstained']} reject{m['unobservableRejected']}/{m['unobservableTotal']}" for a,m in c['metrics'][v].items()})
if __name__=='__main__':
 def stop(signum,frame):
  global STOP
  STOP=True
 signal.signal(signal.SIGINT,stop);signal.signal(signal.SIGTERM,stop);torch.set_num_threads(4);torch.set_num_interop_threads(1)
 p=argparse.ArgumentParser();p.add_argument('mode',choices=['fit','evaluate']);a=p.parse_args();fit() if a.mode=='fit' else evaluate()
