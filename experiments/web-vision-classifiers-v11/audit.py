"""Recount outputs with separate decision math, verify split/provenance/browser evidence."""
import hashlib,importlib.util,json,math,struct,sys
from collections import Counter
from datetime import datetime,timezone
from pathlib import Path
from PIL import Image
ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v11';OLD=ROOT/'.local/vision-classifiers-v10'
AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting']
VARIANTS=['v7-full','v9-full-gate','v10-dual','v10-dual-gate','v11-spatial','v11-spatial-gate']
LEGACY=('new-test48','previous-v6-96','prior-v5-test','prior-v4-test')
def read(p):return json.loads(Path(p).read_text())
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def verify(r):assert sha(r['path'])==r['sha256']
def f32(v):return struct.unpack('f',struct.pack('f',v))[0]
spec=importlib.util.spec_from_file_location('counter_source',ROOT/'experiments/web-vision-classifiers-v9/audit.py')
counter=importlib.util.module_from_spec(spec);spec.loader.exec_module(counter)

def decision(p,s,p10,p9):
 assert len(p)==53 and all(math.isfinite(x) for x in p)
 old=p[:5].copy()
 for j,a in enumerate(AXES):
  if a in p10['behaviorAlpha']:
   q=p10['behaviorAlpha'][a];old[j]=f32(f32((1-q)*p[j])+f32(q*p[15+j]))
 assert p10['reader']['low']==0 and p10['reader']['high']==.5;old[3]=max(p[3],p[40]);new=old.copy()
 for j,k in ((3,46),(4,47)):new[j]=f32(old[j]+f32(s['behavior'][AXES[j]]['alpha']*p[k]))
 oa=[p[41+j]>=math.log(p10['gateThresholds'][a]/(1-p10['gateThresholds'][a])) for j,a in enumerate(AXES)]
 na=[]
 for j,a in enumerate(AXES):
  c=s['gate'][a];fresh=p[48+j]>=math.log(c['threshold']/(1-c['threshold']))
  assert c['mode'] in ('old','new','and');na.append(oa[j] if c['mode']=='old' else fresh if c['mode']=='new' else oa[j] and fresh)
 def result(z,g=None):return {a:'unknown' if g is not None and not g[j] else 'yes' if z[j]>=0 else 'no' for j,a in enumerate(AXES)}
 return {'v7-full':result(p[:5]),'v9-full-gate':counter.decide(p[15:20],p[20:25],p9['gateThresholds']),
  'v10-dual':result(old),'v10-dual-gate':result(old,oa),'v11-spatial':result(new),'v11-spatial-gate':result(new,na)}

def close(a,b):
 assert len(a)==len(b) and all(math.isfinite(x) for x in a+b)
 assert all(abs(x-y)<=.001+.001*abs(y) for x,y in zip(a,b));return max(abs(x-y) for x,y in zip(a,b))

def main():
 d=BASE/'dataset';train=BASE/'training/run1';sel=read(train/'selection.json');pre=read(train/'pre-fit.json');seal=read(d/'seal.json')
 defs=read(d/'definitions.json');end=read(train/'epochs-completed.json');features=read(train/'feature-provenance.json');evaluation=read(BASE/'evaluation/result.json')
 assert defs['at']<seal['at']<pre['at']<end['at']<features['compatibilityOpenedAt']<sel['selectedAt']<evaluation['at']
 assert defs['protocolSha256']==pre['protocol']['sha256'] and end['compatibilityOpened'] is False
 assert sel['exposedCompatibilityUsedForSelection'] is True and sel['freshTestUsedForSelection'] is False and features['freshTestOpened'] is False
 for r in [pre['protocol'],pre['manifest'],pre['v10Selection'],pre['v10Checkpoint'],sel['checkpoint'],sel['onnx'],sel['manifest'],sel['compatibility'],evaluation['selection'],evaluation['dataset'],*seal['manifests'].values()]:verify(r)
 for mapping in (pre['sources'],pre['dependencies'],seal['reviews'],seal['priorManifests']):
  for file,digest in mapping.items():assert sha(ROOT/file)==digest
 tv=read(d/'trainval.json')['samples'];compat=read(d/'compatibility.json')['samples'];fresh=read(d/'fresh-test.json')['samples'];samples=tv+compat+fresh
 assert len(tv)==592 and len(compat)==456 and len(fresh)==64 and len(samples)==1112
 for key in ('sampleId','sha256','decodedRgbSha256'):assert len({s[key] for s in samples})==1112
 groups={};ids={s['sampleId']:s for s in samples}
 for s in samples:
  assert groups.setdefault(s['groupId'],s['split'])==s['split'] and sha(s['path'])==s['sha256']
  with Image.open(s['path']) as im:
   im=im.convert('RGB');assert hashlib.sha256(f'RGB:{im.width}x{im.height}:'.encode()+im.tobytes()).hexdigest()==s['decodedRgbSha256']
 assert not set(ids)&{s['sampleId'] for s in read(ROOT/'.local/vision-classifiers-v8/dataset/diagnostic.json')['samples']}
 for original in read(OLD/'dataset/trainval.json')['samples']+read(OLD/'dataset/evaluation.json')['samples']:
  assert all(ids[original['sampleId']][k]==original[k] for k in ('sha256','decodedRgbSha256','groupId','labels','observable'))
 assert len(defs['boards'])==14
 for board in defs['boards']:
  name=board['boardId'];review=read(d/f'reviews/{name}.json');receipt=read(d/f'image-receipt-{name}.json');path=d/f'boards/{name}.png'
  assert review['at']<seal['at'] and review['modelPredictionsSeen'] is False and review['inspectedCells']==16 and sha(path)==review['sourceSha256']==receipt['sha256']
  with Image.open(path) as im:
   im=im.convert('RGB')
   for cell in board['scenes']:
    s=ids[f"v11-{name}-{cell['index']:02d}"];r=review['cells'][str(cell['index'])]
    assert s['labels']==r['labels'] and s['observable']==r['observable'] and s['scenario']==cell['scenario']==r['scenario']
    assert s['split']==board['split'] and s['groupId']==board['groupId']
    crop=im.crop(s['extractionBox']);assert hashlib.sha256(f'RGB:{crop.width}x{crop.height}:'.encode()+crop.tobytes()).hexdigest()==s['decodedRgbSha256']
 for phase,photos,n in [('train',408,816),('validation',184,184),('compatibility',456,456)]:
  expected={s['sampleId'] for s in samples if s['split']==phase};rows=features[phase]
  assert len(expected)==photos and len(rows)==n and {r['sampleId'] for r in rows}==expected
  assert all(v==1 for v in Counter((r['sampleId'],r['augmentation']) for r in rows).values())
  assert {r['augmentation'] for r in rows}==({0,1} if phase=='train' else {0})
 assert {s['sampleId'] for s in fresh}.isdisjoint(r['sampleId'] for phase in ('train','validation','compatibility') for r in features[phase])
 p10=read(OLD/'training/run1/selection.json');p9=read(ROOT/'.local/vision-classifiers-v9/training/run1/selection.json')
 rows=evaluation['rows'];manifest=read(d/'evaluation.json')['samples'];assert len(rows)==520 and manifest==fresh+compat
 for r,s in zip(rows,manifest):
  assert all(r[k]==v for k,v in s.items()) and decision(r['logits'],sel,p10,p9)==r['predictions']
  assert all(r['observableForVariant'][v]==s['observable'] for v in VARIANTS)
  for a in AXES[:3]:assert r['predictions']['v11-spatial'][a]==r['predictions']['v10-dual'][a]
 for kind,key in [('cohorts','cohort'),('scenarios','scenario')]:
  for name,c in evaluation[kind].items():
   group=[r for r in rows if r[key]==name and (kind=='cohorts' or r['cohort']=='new-test')];assert len(group)==c['photos']
   for v in VARIANTS:
    for a in AXES:assert counter.recount(group,v,a)==c['metrics'][v][a]
 historical={r['sampleId']:r for r in read(OLD/'evaluation/result.json')['rows']};old_max=0
 protection={a:{'previousCorrect':0,'lostWithoutGate':0,'lostWithGate':0,'knownAbstained':0,'previousVisibilityCorrect':0,'visibilityCorrectLost':0} for a in AXES}
 for r in rows:
  if r['split']!='compatibility':continue
  old=historical[r['sampleId']];assert r['fullInputSha256']==old['fullInputSha256'] and r['roiInputSha256']==old['roiInputSha256'];old_max=max(old_max,close(r['logits'][:46],old['logits']))
  for v in VARIANTS[:4]:assert r['predictions'][v]==old['predictions'][v]
  for a in AXES:
   truth=r['labels'][a];before=r['predictions']['v10-dual-gate'][a];new=r['predictions']['v11-spatial-gate'][a];p=protection[a]
   if truth in ('yes','no'):
    p['previousCorrect']+=before==truth;p['lostWithoutGate']+=before==truth and r['predictions']['v11-spatial'][a]!=truth;p['lostWithGate']+=before==truth and new!=truth;p['knownAbstained']+=new=='unknown'
   obs=r['observable'][a]
   if obs is not None:
    was_correct=(before!='unknown')==obs;p['previousVisibilityCorrect']+=was_correct;p['visibilityCorrectLost']+=was_correct and ((new!='unknown')!=obs)
 assert all(all(v==0 for k,v in p.items() if k in ('lostWithoutGate','lostWithGate','knownAbstained','visibilityCorrectLost')) for p in protection.values())
 sys.path.insert(0,str(Path(__file__).parent));import common
 valid=[s for s in tv if s['split']=='validation'];session=common.core.session(sel['onnx']['path']);vr=[]
 for s in valid:
  p=session.run(['logits'],{'images':common.tensor(s)[None].numpy(),'details':common.tensor(s,'roi')[None].numpy()})[0][0].tolist();pred=decision(p,sel,p10,p9);r={**s,'predictions':pred};vr.append(r)
  for a in AXES:
   truth=s['labels'][a]
   if truth in ('yes','no') and pred['v10-dual'][a]==truth:assert pred['v11-spatial'][a]==truth
   if s['observable'][a] is not None and (pred['v10-dual-gate'][a]!='unknown')==s['observable'][a]:assert (pred['v11-spatial-gate'][a]!='unknown')==s['observable'][a]
 for a,c in sel['behavior'].items():
  for name,group in [('newValidation',[r for r in vr if r['cohort']=='v11-validation']),('validation',vr),('compatibility',[r for r in rows if r['split']=='compatibility'])]:
   assert sum(r['labels'][a] in ('yes','no') and r['labels'][a]==r['predictions']['v11-spatial'][a] for r in group)==c['counts'][name]
 web={}
 for provider in ('wasm','webgpu'):
  data=read(BASE/f'web/results/{provider}.json');assert data['provider']==provider and data['experiment']=='v11-spatial-protected' and data['warmups']==2 and data['at']>evaluation['at'] and data['modelSha256']==sel['onnx']['sha256']
  for file,digest in data['source'].items():assert sha(ROOT/file)==digest
  actual={r['sampleId']:r for r in data['rows']};assert len(actual)==len(data['rows'])==520 and set(actual)=={r['sampleId'] for r in rows};maximum=0
  for r in rows:
   x=actual[r['sampleId']];assert x['sampleSha256']==r['sha256'] and x['fullInputSha256']==r['fullInputSha256'] and x['roiInputSha256']==r['roiInputSha256']
   maximum=max(maximum,close(x['logits'],r['logits']));assert decision(x['logits'],sel,p10,p9)==x['predictions']==r['predictions']
  times=sorted(r['inferenceMs'] for r in data['rows']);assert all(math.isfinite(t) and t>=0 for t in times)
  web[provider]={'photos':520,'encoderPasses':1040,'decisionsCompared':520*6*5,'decisionDifferences':0,'maxAbsoluteLogitDifference':maximum,
   'inferenceMsMedian':(times[259]+times[260])/2,'inferenceMsP95NearestRank':times[math.ceil(len(times)*.95)-1],'sessionCreateMs':data['sessionCreateMs'],
   'environment':data['environment'],'visibleAtStart':data['visibleAtStart'],'visibleAtEnd':data['visibleAtEnd'],'visibilityEvents':data['visibility']}
 result={'at':datetime.now(timezone.utc).isoformat(),'status':'passed','verification':'Parent self-check, not independent role approval','modelAutomaticallyPromoted':False,
  'originalPhotosVerified':1112,'newPhotosReviewed':224,'gradientTrainPhotos':408,'validationPhotos':184,'compatibilitySelectionPhotos':456,'freshTestPhotos':64,
  'noPhotoOrFamilyOverlapAcrossPartitions':True,'priorLabelsUnchanged':True,'noFreshTestUsedForSelection':True,'sourceHashesMatch':True,'metricsIndependentlyRecounted':True,
  'historicalComparisonPathsReproduced':True,'originalOutputMaxAbsoluteDifference':old_max,'compatibility456Protection':protection,'browser':web,'scriptSha256':sha(__file__),
  'counterSourceSha256':sha(ROOT/'experiments/web-vision-classifiers-v9/audit.py'),'evidenceSha256':{str(p.relative_to(ROOT)):sha(p) for p in (train/'selection.json',BASE/'evaluation/result.json',d/'seal.json',BASE/'web/results/wasm.json',BASE/'web/results/webgpu.json')}}
 with (BASE/'evaluation/audit.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 print(json.dumps({k:v for k,v in result.items() if k!='evidenceSha256'},ensure_ascii=False,indent=2))

if __name__=='__main__':main()
