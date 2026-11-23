"""Separate recount and decision arithmetic; explicitly audit replay/test overlap."""
import hashlib,importlib.util,json,math,struct,sys
from collections import Counter
from datetime import datetime,timezone
from pathlib import Path
from PIL import Image
ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v15';OLD=ROOT/'.local/vision-classifiers-v14'
AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting'];VARIANTS=['v7-full','v11-spatial-gate','v12-replay','v12-replay-gate','v13-visibility-gate','v14-visibility-gate','v15-spatial-repair']
def read(p):return json.loads(Path(p).read_text())
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def verify(r):assert sha(r['path'])==r['sha256']
def f32(x):return struct.unpack('f',struct.pack('f',x))[0]
spec=importlib.util.spec_from_file_location('prior_v14_audit',ROOT/'experiments/web-vision-classifiers-v14/audit.py');prior=importlib.util.module_from_spec(spec);spec.loader.exec_module(prior)
def decide(p,s,p14,p13,p12,p11,p10,p9):
 assert len(p)==68 and all(math.isfinite(x) for x in p);old=prior.decide(p[:66],p14,p13,p12,p11,p10,p9);answer=old['v14-visibility-gate'].copy();c=s['phone'];t=c['threshold'];assert 0<t<1 and c['mode'] in ('old','new','and');was=answer['phone_interaction']!='unknown';fresh=p[66]>=math.log(t/(1-t));accepted=was if c['mode']=='old' else fresh if c['mode']=='new' else was and fresh
 answer['phone_interaction']=old['v12-replay']['phone_interaction'] if accepted else 'unknown'
 raw=f32(max(p[3],p[40])+f32(f32(p11['behavior']['reading_or_writing']['alpha'])*p[46]));value=f32(raw+f32(f32(s['reading']['alpha'])*p[67]))
 if answer['reading_or_writing']!='unknown':answer['reading_or_writing']='yes' if value>=0 else 'no'
 return {**old,'v15-spatial-repair':answer}
def close(a,b):
 assert len(a)==len(b) and all(math.isfinite(x) for x in a+b);assert all(abs(x-y)<=.001+.001*abs(y) for x,y in zip(a,b));return max(abs(x-y) for x,y in zip(a,b))
def main():
 d=BASE/'dataset';t=BASE/'training/run1';sel=read(t/'selection.json');pre=read(t/'pre-fit.json');end=read(t/'epochs-completed.json');feat=read(t/'feature-provenance.json');seal=read(d/'seal.json');defs=read(d/'definitions.json');e=read(BASE/'evaluation/result.json')
 assert defs['at']<seal['at']<pre['at']<end['at']<sel['selectedAt']<e['freshTestOpenedAt']<e['at'];assert defs['protocolSha256']==pre['protocol']['sha256']
 assert pre['replayUsedForGradientTraining'] is True and sel['replayUsedForGradientTraining'] is True and sel['freshTestUsedForSelection'] is False and end['freshTestOpened'] is False and feat['freshTestOpened'] is False
 for r in [pre['protocol'],pre['manifest'],pre['replay'],pre['v14Selection'],pre['v14Checkpoint'],sel['checkpoint'],sel['onnx'],sel['manifest'],sel['replay'],e['selection'],e['dataset'],*seal['manifests'].values()]:verify(r)
 for mapping in (pre['sources'],pre['dependencies'],seal['reviews'],seal['priorManifests'],read(BASE/'before.json')['protected']):
  for file,digest in mapping.items():assert sha(ROOT/file)==digest,file
 tv=read(d/'trainval.json')['samples'];rep=read(d/'replay.json')['samples'];fresh=read(d/'fresh-test.json')['samples'];all_photos=tv+fresh;byid={s['sampleId']:s for s in all_photos}
 assert len(tv)==1816 and len(rep)==712 and len(fresh)==64 and len(all_photos)==1880
 for key in ('sampleId','sha256','decodedRgbSha256'):assert len({s[key] for s in all_photos})==1880
 groups={}
 for s in all_photos:
  assert groups.setdefault(s['groupId'],s['split'])==s['split'] and sha(s['path'])==s['sha256']
  with Image.open(s['path']) as im:
   im=im.convert('RGB');assert hashlib.sha256(f'RGB:{im.width}x{im.height}:'.encode()+im.tobytes()).hexdigest()==s['decodedRgbSha256']
 assert {s['sampleId'] for s in rep}=={s['sampleId'] for s in tv if s.get('trainingRole')=='replay'}
 assert all(byid[s['sampleId']]==s and s['split']=='train' for s in rep)
 for original in read(OLD/'dataset/trainval.json')['samples']+read(OLD/'dataset/evaluation.json')['samples']:
  assert all(byid[original['sampleId']][k]==original[k] for k in ('sha256','decodedRgbSha256','groupId','labels','observable'))
 assert not set(byid)&{s['sampleId'] for s in read(ROOT/'.local/vision-classifiers-v8/dataset/diagnostic.json')['samples']}
 assert len(defs['boards'])==12
 for b in defs['boards']:
  name=b['boardId'];review=read(d/f'reviews/{name}.json');receipt=read(d/f'image-receipt-{name}.json');path=d/f'boards/{name}.png';assert review['at']<seal['at'] and review['modelPredictionsSeen'] is False and review['inspectedCells']==16 and sha(path)==review['sourceSha256']==receipt['sha256']
  with Image.open(path) as im:
   im=im.convert('RGB')
   for c in b['scenes']:
    s=byid[f"v15-{name}-{c['index']:02d}"];r=review['cells'][str(c['index'])];assert s['labels']==r['labels'] and s['observable']==r['observable'] and s['scenario']==r['scenario']==c['scenario'];assert s['split']==b['split'] and s['groupId']==b['groupId'];crop=im.crop(s['extractionBox']);assert hashlib.sha256(f'RGB:{crop.width}x{crop.height}:'.encode()+crop.tobytes()).hexdigest()==s['decodedRgbSha256']
 for phase,n,photos in [('train',2296,1504),('validation',312,312)]:
  rows=feat[phase];expected=[s for s in tv if s['split']==phase];assert len(rows)==n and len(expected)==photos and {r['sampleId'] for r in rows}=={s['sampleId'] for s in expected}
  actual=Counter((r['sampleId'],r['augmentation']) for r in rows);wanted=Counter((s['sampleId'],a) for s in expected for a in ((0,1) if phase=='train' and s['trainingRole']!='replay' else (0,)));assert actual==wanted
 assert {s['sampleId'] for s in fresh}.isdisjoint(r['sampleId'] for phase in ('train','validation') for r in feat[phase])
 p14=read(OLD/'training/run1/selection.json');p13=read(ROOT/'.local/vision-classifiers-v13/training/run1/selection.json');p12=read(ROOT/'.local/vision-classifiers-v12/training/run1/selection.json');p11=read(ROOT/'.local/vision-classifiers-v11/training/run1/selection.json');p10=read(ROOT/'.local/vision-classifiers-v10/training/run1/selection.json');p9=read(ROOT/'.local/vision-classifiers-v9/training/run1/selection.json');manifest=read(d/'evaluation.json')['samples'];rows=e['rows'];assert len(rows)==776 and manifest==fresh+rep
 for r,s in zip(rows,manifest):
  assert all(r[k]==v for k,v in s.items()) and decide(r['logits'],sel,p14,p13,p12,p11,p10,p9)==r['predictions'];assert all(r['observableForVariant'][v]==s['observable'] for v in VARIANTS)
  before=r['predictions']['v14-visibility-gate'];after=r['predictions']['v15-spatial-repair']
  assert (before['reading_or_writing']=='unknown')==(after['reading_or_writing']=='unknown')
  if after['phone_interaction']!='unknown':assert after['phone_interaction']==r['predictions']['v12-replay']['phone_interaction']
  for a in ('person_visible','head_down','desk_resting'):assert before[a]==after[a]
 for kind,key in [('cohorts','cohort'),('scenarios','scenario')]:
  for name,c in e[kind].items():
   group=[r for r in rows if r[key]==name and (kind=='cohorts' or r['cohort']=='new-test')];assert len(group)==c['photos']
   for v in VARIANTS:
    for a in AXES:assert prior.prior.prior.prior.counter.recount(group,v,a)==c['metrics'][v][a]
 historical={r['sampleId']:r for r in read(OLD/'evaluation/result.json')['rows']};protection={a:{'previousCorrect':0,'lostWithGate':0,'newKnownAbstained':0,'knownAbstained':0,'previousKnownAbstained':0,'visibilityCorrectLost':0} for a in AXES};maximum=0
 for r in rows[64:]:
  old=historical[r['sampleId']];assert r['fullInputSha256']==old['fullInputSha256'] and r['roiInputSha256']==old['roiInputSha256'];maximum=max(maximum,close(r['logits'][:66],old['logits']))
  for v in VARIANTS[:-1]:assert r['predictions'][v]==old['predictions'][v]
  for a in AXES:
   truth=r['labels'][a];before=r['predictions']['v14-visibility-gate'][a];after=r['predictions']['v15-spatial-repair'][a];p=protection[a]
   if truth in ('yes','no'):
    p['previousCorrect']+=before==truth;p['lostWithGate']+=before==truth and after!=truth;p['newKnownAbstained']+=before!='unknown' and after=='unknown';p['knownAbstained']+=after=='unknown';p['previousKnownAbstained']+=before=='unknown'
   obs=r['observable'][a]
   if obs is not None:p['visibilityCorrectLost']+=((before!='unknown')==obs) and ((after!='unknown')!=obs)
 assert all(p[k]==0 for p in protection.values() for k in ('lostWithGate','newKnownAbstained','visibilityCorrectLost'))
 expected_phone={r['sampleId'] for r in historical.values() if r['observable']['phone_interaction'] is not None and ((r['predictions']['v14-visibility-gate']['phone_interaction']!='unknown')!=r['observable']['phone_interaction'])}
 expected_reading={r['sampleId'] for r in historical.values() if r['labels']['reading_or_writing'] in ('yes','no') and r['predictions']['v12-replay']['reading_or_writing']!=r['labels']['reading_or_writing']}
 assert set(feat['hardReplay']['phone'])==expected_phone and set(feat['hardReplay']['reading'])==expected_reading
 for task,candidates in sel['candidates'].items():
  for key,c in candidates.items():verify(c['checkpoint']);assert len(c['validation'])==312 and len(c['replay'])==712
  chosen=sel[task];assert chosen['eligible'] and chosen['protectedBehaviorLost']==chosen['protectedVisibilityLost']==chosen['newKnownAbstained']==0
  assert chosen['rank']==min(c['rank'] for c in chosen['choices'] if c['eligible'])
 sys.path.insert(0,str(Path(__file__).parent));import common
 session=common.core.session(sel['onnx']['path']);valid=[s for s in tv if s['split']=='validation'];validation=[]
 for s in valid:
  p=session.run(['logits'],{'images':common.tensor(s)[None].numpy(),'details':common.tensor(s,'roi')[None].numpy()})[0][0].tolist();pred=decide(p,sel,p14,p13,p12,p11,p10,p9);validation.append({**s,'predictions':pred})
  for a in AXES:
   before=pred['v14-visibility-gate'][a];after=pred['v15-spatial-repair'][a]
   if s['labels'][a] in ('yes','no'):
    if before==s['labels'][a]:assert after==before
    if before!='unknown':assert after!='unknown'
   if s['observable'][a] is not None and ((before!='unknown')==s['observable'][a]):assert (after!='unknown')==s['observable'][a]
 for task,a in (('phone','phone_interaction'),('reading','reading_or_writing')):
  c=sel[task]
  for key,group in [('newValidation',[r for r in validation if r['cohort']=='v15-validation']),('validation',validation),('replay',rows[64:])]:
   count=sum(r['observable'][a] is not None and (r['predictions']['v15-spatial-repair'][a]!='unknown')!=r['observable'][a] for r in group) if task=='phone' else sum(r['labels'][a] in ('yes','no') and r['predictions']['v15-spatial-repair'][a]!=r['labels'][a] for r in group)
   assert count==c['errors'][key],(task,key,count,c['errors'])
 web={}
 for provider in ('wasm','webgpu'):
  data=read(BASE/f'web/results/{provider}.json');assert data['experiment']=='v15-spatial-repair' and data['provider']==provider and data['modelSha256']==sel['onnx']['sha256'] and data['warmups']==2 and data['at']>e['at']
  for file,digest in data['source'].items():assert sha(ROOT/file)==digest
  actual={r['sampleId']:r for r in data['rows']};assert len(actual)==len(data['rows'])==776 and set(actual)=={r['sampleId'] for r in rows};error=0
  for r in rows:
   x=actual[r['sampleId']];assert x['sampleSha256']==r['sha256'] and x['fullInputSha256']==r['fullInputSha256'] and x['roiInputSha256']==r['roiInputSha256'];error=max(error,close(x['logits'],r['logits']));assert decide(x['logits'],sel,p14,p13,p12,p11,p10,p9)==x['predictions']==r['predictions']
  times=sorted(r['inferenceMs'] for r in data['rows']);assert all(math.isfinite(t) and t>=0 for t in times)
  web[provider]={'photos':776,'encoderPasses':1552,'decisionsCompared':776*7*5,'decisionDifferences':0,'maxAbsoluteLogitDifference':error,'inferenceMsMedian':(times[387]+times[388])/2,'inferenceMsP95NearestRank':times[math.ceil(len(times)*.95)-1],'sessionCreateMs':data['sessionCreateMs'],'environment':data['environment'],'visibleAtStart':data['visibleAtStart'],'visibleAtEnd':data['visibleAtEnd'],'visibilityEvents':data['visibility']}
 result={'at':datetime.now(timezone.utc).isoformat(),'status':'passed','verification':'Parent self-check, not independent role approval','modelAutomaticallyPromoted':False,'originalPhotosVerified':1880,'newPhotosReviewed':192,'gradientTrainPhotos':1504,'validationPhotos':312,'replayTrainingAndRegressionPhotos':712,'freshTestPhotos':64,'intentionalTrainRegressionPhotoOverlap':712,'noFreshTestPhotoOrFamilyOverlap':True,'priorLabelsUnchanged':True,'noFreshTestUsedForSelection':True,'sourceHashesMatch':True,'metricsIndependentlyRecounted':True,'historicalComparisonPathsReproduced':True,'originalOutputMaxAbsoluteDifference':maximum,'replay712Protection':protection,'browser':web,'scriptSha256':sha(__file__),'priorAuditSha256':sha(ROOT/'experiments/web-vision-classifiers-v14/audit.py'),'evidenceSha256':{str(p.relative_to(ROOT)):sha(p) for p in (t/'selection.json',BASE/'evaluation/result.json',d/'seal.json',BASE/'web/results/wasm.json',BASE/'web/results/webgpu.json')}}
 with (BASE/'evaluation/audit.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 print(json.dumps({k:v for k,v in result.items() if k!='evidenceSha256'},ensure_ascii=False,indent=2))
if __name__=='__main__':main()
