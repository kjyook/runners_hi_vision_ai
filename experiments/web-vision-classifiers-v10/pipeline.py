"""Freeze general behavior; learn dual-view reading correction and visibility."""
import argparse,copy,os,signal,time
import onnx
from torch.nn import functional as F
from common import *
from selection import target_arrays,select_reader,select_other_axes,select_gate,reading_prediction,LEGACY
STOP=False
VARIANTS=('v7-full','v8-roi','v8-roi-gate','v9-full','v9-full-gate','v10-dual','v10-dual-gate')

def head(base):return nn.Sequential(copy.deepcopy(base.baseline.head[0]),nn.ReLU(),nn.Linear(128,5))

class FrozenV9(nn.Module):
 def __init__(self):
  super().__init__();self.base=load_v7();self.head=head(self.base);self.gate=nn.Linear(1280,5)
  self.v8head=head(self.base);self.v8gate=nn.Linear(1280,5);self.register_buffer('alpha',torch.ones(5))
  selection=read(V9/'training/run1/selection.json');assert sha(selection['checkpoint']['path'])==selection['checkpoint']['sha256']
  state=torch.load(selection['checkpoint']['path'],map_location='cpu',weights_only=True)
  self.load_state_dict(state['state_dict']);self.eval().requires_grad_(False)
 def full_outputs(self,z,original):
  return torch.cat((original,self.v8head(z),self.v8gate(z),(1-self.alpha)*original+self.alpha*self.head(z),self.gate(z)),1)

class Reader(nn.Module):
 def __init__(self,base):
  super().__init__();self.layers=nn.Sequential(nn.Linear(2560,128),nn.ReLU(),nn.Linear(128,1))
  with torch.no_grad():
   self.layers[0].weight[:,:1280].copy_(base.baseline.head[0].weight);self.layers[0].weight[:,1280:].zero_()
   self.layers[0].bias.copy_(base.baseline.head[0].bias)
   self.layers[2].weight.copy_(base.baseline.head[2].weight[3:4]);self.layers[2].bias.copy_(base.baseline.head[2].bias[3:4])
 def forward(self,x):return self.layers(x)

class Visibility(nn.Module):
 def __init__(self):
  super().__init__();self.register_buffer('mean',torch.zeros(2560));self.register_buffer('scale',torch.ones(2560))
  self.layers=nn.Sequential(nn.Linear(2560,64),nn.ReLU(),nn.Linear(64,5))
 def forward(self,x):return self.layers((x-self.mean)/self.scale)

class Comparison(nn.Module):
 def __init__(self):
  super().__init__();self.previous=FrozenV9();self.reader=Reader(self.previous.base);self.visibility=Visibility()
 def forward(self,images,details):
  z,y=v7_features(self.previous.base,images);rz,ry=v7_features(self.previous.base,details)
  previous_full=self.previous.full_outputs(z,y);previous_roi=torch.cat((ry,self.previous.v8head(rz),self.previous.v8gate(rz)),1)
  combined=torch.cat((z,rz),1)
  return torch.cat((previous_full,previous_roi,self.reader(combined),self.visibility(combined)),1)

def masked_loss(p,y,m):
 loss=F.binary_cross_entropy_with_logits(p,y,reduction='none');axes=[]
 for j in range(y.shape[1]):
  parts=[loss[keep,j].mean() for v in (0,1) if (keep:=m[:,j]&(y[:,j]==v)).any()]
  if parts:axes.append(torch.stack(parts).mean())
 if not axes:raise ValueError('No supervised values')
 return torch.stack(axes).mean()

def loop(module,train_fn,val_fn,lr,out,name):
 optimizer=torch.optim.AdamW(module.parameters(),lr=lr,weight_decay=.01);history=[];best=float('inf');best_epoch=0;best_state=None;start=time.monotonic()
 for epoch in range(601):
  if epoch:
   optimizer.zero_grad();loss=train_fn();loss.backward();nn.utils.clip_grad_norm_(module.parameters(),1);optimizer.step()
  with torch.no_grad():tl=float(train_fn());vl=float(val_fn())
  if vl<best-1e-5:best,best_epoch,best_state=vl,epoch,copy.deepcopy(module.state_dict())
  history.append({'epoch':epoch,'trainLoss':tl,'validationLoss':vl,'bestEpoch':best_epoch})
  path=out/f'{name}-recovery.pt';temp=path.with_suffix('.tmp')
  torch.save({'epoch':epoch,'state':module.state_dict(),'optimizer':optimizer.state_dict(),'best':best_state,'bestEpoch':best_epoch,'history':history},temp);os.replace(temp,path)
  if epoch%50==0:print(name,epoch,round(tl,6),round(vl,6),flush=True)
  if STOP:raise RuntimeError('Interrupted. Recovery saved; no fresh test opened.')
  if epoch-best_epoch>=90:break
 module.load_state_dict(best_state);save(out/f'{name}-history.json',history)
 return {'bestEpoch':best_epoch,'completedEpochs':history[-1]['epoch'],'bestValidationLoss':best,'epochLoopSeconds':time.monotonic()-start}

def extract(model,samples,augment=False):
 x=[];full=[];proof=[];expanded=[]
 items=[(s,a) for s in samples for a in ((0,1) if augment else (0,))]
 for start in range(0,len(items),16):
  batch=items[start:start+16];f=torch.stack([tensor(s,'full',a) for s,a in batch]);r=torch.stack([tensor(s,'roi',a) for s,a in batch])
  with torch.inference_mode():
   z,y=v7_features(model.previous.base,f);rz,_=v7_features(model.previous.base,r)
   x.append(torch.cat((z,rz),1).numpy().copy());full.append(model.previous.full_outputs(z,y).numpy().copy())
  for (s,a),fi,ri in zip(batch,f,r):
   expanded.append(s);proof.append({'sampleId':s['sampleId'],'split':s['split'],'augmentation':a,
      'fullInputSha256':hashlib.sha256(fi.numpy().tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(ri.numpy().tobytes()).hexdigest()})
  if (start+16)%128==0:print('features',start+16,'/',len(items),flush=True)
 return torch.from_numpy(np.concatenate(x)),np.concatenate(full),proof,expanded

def fit():
 core.set_seed(20261017);out=BASE/'training/run1';out.mkdir(parents=True,exist_ok=False)
 manifest=BASE/'dataset/trainval.json';data=read(manifest)['samples'];assert len(data)==432 and all(s['split'] in ('train','validation') for s in data)
 sources={str(p.relative_to(ROOT)):sha(p) for p in Path(__file__).parent.glob('*.py')}
 dependencies=[ROOT/p for p in ('experiments/web-vision-classifiers-v9/common.py','experiments/web-vision-classifiers-v8/common.py','experiments/web-vision-classifiers-v7/train.py','experiments/web-vision-classifiers-v2/training/core.py')]
 save(out/'pre-fit.json',{'at':now(),'protocol':record(Path(__file__).parent/'README.md'),'manifest':record(manifest),
      'sources':sources,'dependencies':{str(p.relative_to(ROOT)):sha(p) for p in dependencies},'v7':record(V7/'v7-selected.pt'),'v9':record(V9/'training/run1/v9-selected.pt')})
 model=Comparison().eval();frozen={k:v.clone() for k,v in model.previous.state_dict().items()}
 train=[s for s in data if s['split']=='train'];valid=[s for s in data if s['split']=='validation'];assert len(train)==312 and len(valid)==120
 x,old,tp,expanded=extract(model,train,True);vx,original,vp,_=extract(model,valid);assert len(x)==624
 yy,mm=target_arrays(expanded);vyy,vmm=target_arrays(valid);y=torch.tensor(yy,dtype=torch.float32);m=torch.from_numpy(mm);vy=torch.tensor(vyy,dtype=torch.float32);vm=torch.from_numpy(vmm)
 legacy=torch.tensor([s['cohort']=='legacy-train' for s in expanded]);vlegacy=torch.tensor([s['cohort']=='legacy-validation' for s in valid])
 teacher=torch.from_numpy(old[:,3:4]);candidates=[]
 for lam in (.1,1.):
  name=f'reader-{lam}';reader=Reader(model.previous.base).eval()
  def train_loss():
   p=reader(x);return masked_loss(p[~legacy],y[~legacy,3:4],m[~legacy,3:4])+masked_loss(p[legacy],y[legacy,3:4],m[legacy,3:4])+lam*F.mse_loss(p[legacy],teacher[legacy])
  def val_loss():
   p=reader(vx);return .5*masked_loss(p[~vlegacy],vy[~vlegacy,3:4],vm[~vlegacy,3:4])+.5*masked_loss(p[vlegacy],vy[vlegacy,3:4],vm[vlegacy,3:4])
  history=loop(reader,train_loss,val_loss,.0003,out,name)
  with torch.no_grad():logits=reader(vx).numpy()[:,0];bce=float(masked_loss(torch.from_numpy(logits[:,None]),vy[:,3:4],vm[:,3:4]))
  path=out/f'{name}-selected.pt';torch.save(reader.state_dict(),path)
  candidates.append({'name':name,'lambda':lam,'history':history,'validationLogits':logits.tolist(),'validationBCE':bce,'checkpoint':record(path)})
 gy,gm=target_arrays(expanded,True);gvy,gvm=target_arrays(valid,True);assert gm.all() and gvm.all()
 gy=torch.tensor(gy,dtype=torch.float32);gm=torch.from_numpy(gm);gvy=torch.tensor(gvy,dtype=torch.float32);gvm=torch.from_numpy(gvm)
 gate=Visibility().eval();gate.mean.copy_(x.mean(0));gate.scale.copy_(x.std(0,unbiased=False).clamp_min(.001))
 gate_history=loop(gate,lambda:masked_loss(gate(x),gy,gm),lambda:masked_loss(gate(vx),gvy,gvm),.001,out,'visibility')
 model.visibility.load_state_dict(gate.state_dict());save(out/'epochs-completed.json',{'at':now(),'candidates':candidates,'gateHistory':gate_history,'compatibilityOpened':False})
 # Exposed selection data are opened only after all gradient/epoch fitting has ended.
 compatibility_path=BASE/'dataset/compatibility.json';compatibility_opened=now();compat=read(compatibility_path)['samples'];assert len(compat)==392 and all(s['split']=='compatibility' for s in compat)
 cx,coriginal,cp,_=extract(model,compat)
 for candidate in candidates:
  reader=Reader(model.previous.base).eval();reader.load_state_dict(torch.load(candidate['checkpoint']['path'],map_location='cpu',weights_only=True))
  with torch.no_grad():candidate['compatibilityLogits']=reader(cx).numpy()[:,0].tolist()
 selection=select_reader(candidates,original[:,:5],coriginal[:,:5],valid,compat)
 chosen=next(c for c in candidates if c['name']==selection['candidate']);model.reader.load_state_dict(torch.load(chosen['checkpoint']['path'],map_location='cpu',weights_only=True))
 other=select_other_axes(original[:,:5],original[:,15:20],coriginal[:,:5],coriginal[:,15:20],valid,compat)
 with torch.no_grad():choices=select_gate(gate(vx).numpy(),gate(cx).numpy(),valid,compat)
 thresholds={a:v['threshold'] for a,v in choices.items()};alpha={a:v['alpha'] for a,v in other.items()}
 assert all(torch.equal(v,model.previous.state_dict()[k]) for k,v in frozen.items())
 model.eval().requires_grad_(False);checkpoint=out/'v10-selected.pt';torch.save({'state_dict':model.state_dict()},checkpoint)
 export=out/'v10-selected.onnx';sample=valid[0];f=tensor(sample)[None];r=tensor(sample,'roi')[None]
 torch.onnx.export(model,(f,r),str(export),input_names=['images','details'],output_names=['logits'],opset_version=17,dynamo=False,do_constant_folding=True)
 onnx.checker.check_model(onnx.load(str(export)));session=core.session(export);parity=[]
 policy={'behaviorAlpha':alpha,'reader':selection,'gateThresholds':thresholds}
 t8=read(V8/'training/run1/selection.json')['gateThresholds'];t9=read(V9/'training/run1/selection.json')['gateThresholds']
 for s in valid:
  f=tensor(s)[None];r=tensor(s,'roi')[None]
  with torch.no_grad():p=model(f,r).numpy()[0]
  q=session.run(['logits'],{'images':f.numpy(),'details':r.numpy()})[0][0];assert np.allclose(p,q,atol=.001,rtol=.001)
  assert decisions(p,policy,t8,t9)==decisions(q,policy,t8,t9)
  parity.append({'sampleId':s['sampleId'],'maxAbsoluteError':float(abs(p-q).max())})
 save(out/'feature-provenance.json',{'train':tp,'validation':vp,'compatibility':cp,'compatibilityOpenedAt':compatibility_opened,'gradientPhotos':312,'gradientFeatureRows':624,'freshTestOpened':False,'views':['full','roi']})
 save(out/'selection.json',{'selectedAt':now(),'modelId':'v10-protected-dual-reading-visibility','candidates':candidates,'reader':selection,
      'otherAxes':other,'behaviorAlpha':alpha,'gateHistory':gate_history,'gateChoices':choices,'gateThresholds':thresholds,
      'checkpoint':record(checkpoint),'onnx':record(export),'manifest':record(manifest),'compatibility':record(compatibility_path),
      'baselineFrozen':True,'validationParity':parity,'parameters':sum(p.numel() for p in model.parameters()),
      'exposedCompatibilityUsedForSelection':True,'freshTestUsedForSelection':False})
 print('SELECTED',selection['candidate'],'low/high',selection['low'],selection['high'],'alpha',alpha,'gate',thresholds,flush=True)

def decisions(logits,selection,v8thresholds,v9thresholds):
 p=np.asarray(logits);assert p.shape==(46,) and np.isfinite(p).all()
 v7=p[:5];v9=p[15:20];new=v7.copy()
 for j,a in enumerate(AXES):
  if a in selection['behaviorAlpha']:new[j]=(1-selection['behaviorAlpha'][a])*v7[j]+selection['behaviorAlpha'][a]*v9[j]
 read=selection['reader'];new[3]=1. if reading_prediction(v7[3],p[40],read['low'],read['high']) else -1.
 return {'v7-full':predict(v7),'v8-roi':predict(p[30:35]),'v8-roi-gate':old_predict(p[30:35],p[35:40],v8thresholds),
  'v9-full':predict(v9),'v9-full-gate':predict(v9,p[20:25],v9thresholds),'v10-dual':predict(new),'v10-dual-gate':predict(new,p[41:46],selection['gateThresholds'])}

def evaluate():
 out=BASE/'evaluation';out.mkdir(parents=True,exist_ok=False);sp=BASE/'training/run1/selection.json';selection=read(sp)
 assert sha(selection['onnx']['path'])==selection['onnx']['sha256'];session=core.session(selection['onnx']['path'])
 v8=read(V8/'training/run1/selection.json');v9=read(V9/'training/run1/selection.json');reference=core.session(v9['onnx']['path'])
 dp=BASE/'dataset/evaluation.json';data=read(dp)['samples'];assert len(data)==456;rows=[]
 for i,s in enumerate(data):
  f=tensor(s)[None].numpy();r=tensor(s,'roi')[None].numpy();started=time.monotonic();p=session.run(['logits'],{'images':f,'details':r})[0][0];elapsed=time.monotonic()-started
  q=reference.run(['logits'],{'images':f})[0][0];qr=reference.run(['logits'],{'images':r})[0][0]
  assert np.allclose(p[:25],q,atol=.001,rtol=.001) and np.allclose(p[25:40],qr[:15],atol=.001,rtol=.001)
  predictions=decisions(p,selection,v8['gateThresholds'],v9['gateThresholds'])
  assert predictions['v7-full']==predict(q[:5]) and predictions['v9-full']==predict(q[15:20])
  assert predictions['v9-full-gate']==predict(q[15:20],q[20:],v9['gateThresholds'])
  assert predictions['v8-roi']==predict(qr[5:10]) and predictions['v8-roi-gate']==old_predict(qr[5:10],qr[10:15],v8['gateThresholds'])
  rows.append({**s,'logits':p.tolist(),'fullInputSha256':hashlib.sha256(f.tobytes()).hexdigest(),'roiInputSha256':hashlib.sha256(r.tobytes()).hexdigest(),
   'predictions':predictions,'observableForVariant':{v:s['observable'] for v in VARIANTS},'comparisonGraphSeconds':elapsed})
  if (i+1)%64==0:print('evaluated',i+1,flush=True)
 cohorts={};scenarios={}
 for cohort in dict.fromkeys(r['cohort'] for r in rows):
  group=[r for r in rows if r['cohort']==cohort];cohorts[cohort]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
 for scenario in dict.fromkeys(r['scenario'] for r in rows if r['cohort']=='new-test'):
  group=[r for r in rows if r['cohort']=='new-test' and r['scenario']==scenario];scenarios[scenario]={'photos':len(group),'metrics':{v:summarize(group,v) for v in VARIANTS}}
 save(out/'result.json',{'at':now(),'selection':record(sp),'dataset':record(dp),'cohorts':cohorts,'scenarios':scenarios,'rows':rows,
   'limitations':['Compatibility392 were explicitly used for selection, not independent test.','Fresh64 are synthetic adults in4families with single-agent pixel labels.','No test-driven reselection.','Visibility refers to full original frame.']})
 for c,d in cohorts.items():
  print(c)
  for v,m in d['metrics'].items():print(v,{a:f"{q['correct']}/{q['known']} H{q['abstained']} reject{q['unobservableRejected']}/{q['unobservableTotal']}" for a,q in m.items()})

if __name__=='__main__':
 def stop(signum,frame):
  global STOP
  STOP=True
 signal.signal(signal.SIGINT,stop);signal.signal(signal.SIGTERM,stop);torch.set_num_threads(4);torch.set_num_interop_threads(1)
 p=argparse.ArgumentParser();p.add_argument('mode',choices=['fit','evaluate']);a=p.parse_args();fit() if a.mode=='fit' else evaluate()
