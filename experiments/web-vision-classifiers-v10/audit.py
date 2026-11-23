"""Independently recount evidence; compatibility selection is never called fresh testing."""
import hashlib,importlib.util,json,math,struct,sys
from collections import Counter
from datetime import datetime,timezone
from pathlib import Path
from PIL import Image
ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v10';V9=ROOT/'.local/vision-classifiers-v9'
AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting']
VARIANTS=['v7-full','v8-roi','v8-roi-gate','v9-full','v9-full-gate','v10-dual','v10-dual-gate']
LEGACY=('new-test48','previous-v6-96','prior-v5-test','prior-v4-test')
def read(p):return json.loads(Path(p).read_text())
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def verify(r):assert sha(r['path'])==r['sha256']
def f32(v):return struct.unpack('f',struct.pack('f',v))[0]
spec=importlib.util.spec_from_file_location('previous_audit',ROOT/'experiments/web-vision-classifiers-v9/audit.py')
previous_audit=importlib.util.module_from_spec(spec);spec.loader.exec_module(previous_audit)
recount=previous_audit.recount;predict=previous_audit.decide

def decision(p,s,t8,t9):
 assert len(p)==46 and all(math.isfinite(x) for x in p)
 original=p[:5];current=p[15:20];new=list(original)
 for j,a in enumerate(AXES):
  if a in s['behaviorAlpha']:
   alpha=s['behaviorAlpha'][a];new[j]=f32(f32((1-alpha)*original[j])+f32(alpha*current[j]))
 low=s['reader']['low'];high=s['reader']['high']
 yes=original[3]>=0
 if high!=1 and p[40]>=math.log(high/(1-high)):yes=True
 if low!=0 and p[40]<=math.log(low/(1-low)):yes=False
 new[3]=1 if yes else -1
 return {'v7-full':predict(original),'v8-roi':predict(p[30:35]),'v8-roi-gate':predict(p[30:35],p[35:40],t8,True),
  'v9-full':predict(current),'v9-full-gate':predict(current,p[20:25],t9),'v10-dual':predict(new),'v10-dual-gate':predict(new,p[41:],s['gateThresholds'])}

def close(x,y):
 assert len(x)==len(y) and all(math.isfinite(v) for v in x+y)
 assert all(abs(a-b)<=.001+.001*abs(b) for a,b in zip(x,y))
 return max(abs(a-b) for a,b in zip(x,y))

def main():
 d=BASE/'dataset';training=BASE/'training/run1';selection=read(training/'selection.json');pre=read(training/'pre-fit.json')
 seal=read(d/'seal.json');definitions=read(d/'definitions.json');finished=read(training/'epochs-completed.json');features=read(training/'feature-provenance.json');evaluation=read(BASE/'evaluation/result.json')
 assert definitions['at']<seal['at']<pre['at']<finished['at']<features['compatibilityOpenedAt']<selection['selectedAt']<evaluation['at']
 assert definitions['protocolSha256']==pre['protocol']['sha256'];assert finished['compatibilityOpened'] is False
 assert selection['exposedCompatibilityUsedForSelection'] is True and selection['freshTestUsedForSelection'] is False and features['freshTestOpened'] is False
 for r in [pre['protocol'],pre['manifest'],pre['v7'],pre['v9'],selection['checkpoint'],selection['onnx'],selection['manifest'],selection['compatibility'],evaluation['selection'],evaluation['dataset'],*seal['manifests'].values()]:verify(r)
 for mapping in (pre['sources'],pre['dependencies'],seal['reviews'],seal['priorManifests']):
  for name,digest in mapping.items():assert sha(ROOT/name)==digest
 trainval=read(d/'trainval.json')['samples'];compat=read(d/'compatibility.json')['samples'];fresh=read(d/'fresh-test.json')['samples'];all_samples=trainval+compat+fresh
 assert len(trainval)==432 and len(compat)==392 and len(fresh)==64 and len(all_samples)==888
 groups={}
 for key in ('sampleId','sha256','decodedRgbSha256'):assert len({s[key] for s in all_samples})==888
 for s in all_samples:
  assert groups.setdefault(s['groupId'],s['split'])==s['split'];assert sha(s['path'])==s['sha256']
  with Image.open(s['path']) as im:
   image=im.convert('RGB');assert hashlib.sha256(f'RGB:{image.width}x{image.height}:'.encode()+image.tobytes()).hexdigest()==s['decodedRgbSha256']
 ids={s['sampleId']:s for s in all_samples};assert not set(ids)&{s['sampleId'] for s in read(ROOT/'.local/vision-classifiers-v8/dataset/diagnostic.json')['samples']}
 old_train=read(V9/'dataset/trainval.json')['samples'];old_eval=read(V9/'dataset/evaluation.json')['samples']
 for original in old_train+old_eval:
  s=ids[original['sampleId']];assert all(s[k]==original[k] for k in ('sha256','decodedRgbSha256','groupId','labels','observable'))
 for b in definitions['boards']:
  review=read(d/f"reviews/{b['boardId']}.json");assert review['at']<seal['at'] and review['modelPredictionsSeen'] is False and review['inspectedCells']==16
  assert sha(d/f"boards/{b['boardId']}.png")==review['sourceSha256']
  for cell in b['scenes']:
   s=ids[f"v10-{b['boardId']}-{cell['index']:02d}"];r=review['cells'][str(cell['index'])]
   assert s['scenario']==cell['scenario']==r['scenario'] and s['labels']==r['labels'] and s['observable']==r['observable']
   assert s['groupId']==b['groupId'] and s['split']==b['split']
 for phase,photos,feature_count in [('train',312,624),('validation',120,120),('compatibility',392,392)]:
  expected={s['sampleId'] for s in all_samples if s['split']==phase};actual=features[phase]
  assert len(expected)==photos and len(actual)==feature_count and {r['sampleId'] for r in actual}==expected
  counts=Counter((r['sampleId'],r['augmentation']) for r in actual)
  assert all(v==1 for v in counts.values()) and {r['augmentation'] for r in actual}==({0,1} if phase=='train' else {0})
 assert {s['sampleId'] for s in fresh}.isdisjoint(r['sampleId'] for phase in ('train','validation','compatibility') for r in features[phase])
 rows=evaluation['rows'];manifest=read(d/'evaluation.json')['samples'];assert len(rows)==456 and manifest==fresh+compat
 t8=read(ROOT/'.local/vision-classifiers-v8/training/run1/selection.json')['gateThresholds'];t9=read(V9/'training/run1/selection.json')['gateThresholds']
 for r,s in zip(rows,manifest):
  assert all(r[k]==v for k,v in s.items());assert decision(r['logits'],selection,t8,t9)==r['predictions']
  assert all(r['observableForVariant'][v]==s['observable'] for v in VARIANTS)
 for kind,key in [('cohorts','cohort'),('scenarios','scenario')]:
  for name,result in evaluation[kind].items():
   group=[r for r in rows if r[key]==name and (kind=='cohorts' or r['cohort']=='new-test')];assert len(group)==result['photos']
   for v in VARIANTS:
    for a in AXES:assert recount(group,v,a)==result['metrics'][v][a]
 historical={r['sampleId']:r for r in read(V9/'evaluation/result.json')['rows']};old_max=0
 for r in rows:
  if r['split']!='compatibility':continue
  old=historical[r['sampleId']]
  assert r['fullInputSha256']==old['fullInputSha256'] and r['roiInputSha256']==old['roiInputSha256']
  old_max=max(old_max,close(r['logits'][:25],old['fullLogits']),close(r['logits'][25:40],old['roiLogits'][:15]))
  for v in ('v7-full','v8-roi','v8-roi-gate','v9-full','v9-full-gate'):assert r['predictions'][v]==old['predictions'][v]
 protection={a:{'previousCorrect':0,'lostWithoutGate':0,'lostWithGate':0,'knownAbstained':0} for a in AXES}
 for r in rows:
  if r['cohort'] not in LEGACY:continue
  for a in AXES:
   truth=r['labels'][a]
   if truth not in ('yes','no'):continue
   before=r['predictions']['v7-full'][a]==truth
   protection[a]['previousCorrect']+=before
   protection[a]['lostWithoutGate']+=before and r['predictions']['v10-dual'][a]!=truth
   protection[a]['lostWithGate']+=before and r['predictions']['v10-dual-gate'][a]!=truth
   protection[a]['knownAbstained']+=r['predictions']['v10-dual-gate'][a]=='unknown'
 # A bug in promised behavior protection fails the audit. Gate quality remains a reported outcome.
 assert all(r['lostWithoutGate']==0 for r in protection.values())
 sys.path.insert(0,str(Path(__file__).parent));import common
 session=common.core.session(selection['onnx']['path']);valid=[s for s in trainval if s['split']=='validation'];valid_rows=[]
 for s in valid:
  p=session.run(['logits'],{'images':common.tensor(s)[None].numpy(),'details':common.tensor(s,'roi')[None].numpy()})[0][0].tolist()
  valid_rows.append({**s,'logits':p,'predictions':decision(p,selection,t8,t9)})
 for r in valid_rows:
  if r['cohort']=='legacy-validation':
   for a in AXES:
    if r['labels'][a] in ('yes','no') and r['predictions']['v7-full'][a]==r['labels'][a]:assert r['predictions']['v10-dual'][a]==r['labels'][a]
 expected=selection['reader']['counts'];assert expected['newValidation']==recount([r for r in valid_rows if r['cohort']=='v10-validation'],'v10-dual','reading_or_writing')['correct']
 assert expected['allValidation']==recount(valid_rows,'v10-dual','reading_or_writing')['correct']
 assert expected['exposed128']==recount([r for r in rows if r['split']=='compatibility' and r['cohort'] not in LEGACY],'v10-dual','reading_or_writing')['correct']
 assert expected['legacy264']==recount([r for r in rows if r['cohort'] in LEGACY],'v10-dual','reading_or_writing')['correct']
 web={}
 for provider in ('wasm','webgpu'):
  data=read(BASE/f'web/results/{provider}.json');assert data['provider']==provider and data['experiment']=='v10-protected-dual-reading'
  assert data['warmups']==2 and data['at']>evaluation['at'] and data['modelSha256']==selection['onnx']['sha256']
  for file,digest in data['source'].items():assert sha(ROOT/file)==digest
  actual={r['sampleId']:r for r in data['rows']};assert len(actual)==len(data['rows'])==456 and set(actual)=={r['sampleId'] for r in rows}
  maximum=0
  for r in rows:
   x=actual[r['sampleId']];assert x['sampleSha256']==r['sha256'] and x['fullInputSha256']==r['fullInputSha256'] and x['roiInputSha256']==r['roiInputSha256']
   maximum=max(maximum,close(x['logits'],r['logits']));assert decision(x['logits'],selection,t8,t9)==x['predictions']==r['predictions']
  timings=sorted(r['inferenceMs'] for r in data['rows']);assert all(math.isfinite(t) and t>=0 for t in timings)
  web[provider]={'photos':456,'encoderPasses':912,'decisionsCompared':456*7*5,'decisionDifferences':0,'maxAbsoluteLogitDifference':maximum,
    'inferenceMsMedian':(timings[227]+timings[228])/2,'inferenceMsP95NearestRank':timings[math.ceil(len(timings)*.95)-1],
    'sessionCreateMs':data['sessionCreateMs'],'environment':data['environment'],'visibleAtStart':data['visibleAtStart'],'visibleAtEnd':data['visibleAtEnd'],'visibilityEvents':data['visibility']}
 result={'at':datetime.now(timezone.utc).isoformat(),'status':'passed','verification':'Parent self-check, not independent verifier/reviewer approval.',
  'modelAutomaticallyPromoted':False,'originalPhotosVerified':888,'freshPhotosReviewed':192,'priorLabelsUnchanged':True,'gradientTrainPhotos':312,'validationPhotos':120,
  'compatibilitySelectionPhotos':392,'independentFreshTestPhotos':64,'noPhotoOrFamilyOverlapAcrossPartitions':True,'noFreshTestUsedForSelection':True,
  'sourceHashesMatch':True,'original392PredictionsPreserved':True,'originalOutputMaxAbsoluteDifference':old_max,'metricsIndependentlyRecounted':True,
  'legacy264Protection':protection,'browser':web,'scriptSha256':sha(__file__),'recountSourceSha256':sha(ROOT/'experiments/web-vision-classifiers-v9/audit.py'),
  'evidenceSha256':{str(p.relative_to(ROOT)):sha(p) for p in (training/'selection.json',BASE/'evaluation/result.json',d/'seal.json',BASE/'web/results/wasm.json',BASE/'web/results/webgpu.json')}}
 with (BASE/'evaluation/audit.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 print(json.dumps({k:v for k,v in result.items() if k!='evidenceSha256'},ensure_ascii=False,indent=2))

if __name__=='__main__':main()
