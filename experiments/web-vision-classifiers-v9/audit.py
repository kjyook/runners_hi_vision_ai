"""Recount sealed evidence independently; does not fit or change selection."""
import hashlib
import importlib.util
import json
import math
from collections import Counter
from datetime import datetime,timezone
from pathlib import Path
from PIL import Image

ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v9';V8=ROOT/'.local/vision-classifiers-v8'
AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting']
VARIANTS=['v7-full','v8-roi-gate','v8-roi','v8-full','v9-full','v9-full-gate']

def read(p):return json.loads(Path(p).read_text())
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def verify_record(r):assert sha(r['path'])==r['sha256']

def decide(logits,gate=None,thresholds=None,hierarchy=False):
    assert len(logits)==5 and all(math.isfinite(x) for x in logits)
    result={a:'yes' if x>=0 else 'no' for a,x in zip(AXES,logits)}
    if gate is not None:
        assert len(gate)==5 and all(math.isfinite(x) for x in gate)
        valid={a:x>=math.log(thresholds[a]/(1-thresholds[a])) for a,x in zip(AXES,gate)}
        result={a:result[a] if valid[a] and (not hierarchy or valid['person_visible']) else 'unknown' for a in AXES}
    return result

def decisions(r,t,t8):
    f,c=r['fullLogits'],r['roiLogits'];assert len(f)==len(c)==25
    return dict(zip(VARIANTS,[decide(f[:5]),decide(c[5:10],c[10:15],t8,True),decide(c[5:10]),decide(f[5:10]),
                              decide(f[15:20]),decide(f[15:20],f[20:],t)]))

def close(x,y):
    assert len(x)==len(y) and all(math.isfinite(v) for v in x+y)
    assert all(abs(a-b)<=.001+.001*abs(b) for a,b in zip(x,y))
    return max(abs(a-b) for a,b in zip(x,y))

def recount(rows,v,a):
    c=Counter((r['labels'][a],r['predictions'][v][a]) for r in rows)
    obs=Counter((r['observable'][a],r['predictions'][v][a]=='unknown') for r in rows)
    tp,tn,fp,fn,pa,na=[c[k] for k in [('yes','yes'),('no','no'),('no','yes'),('yes','no'),('yes','unknown'),('no','unknown')]]
    known=tp+tn+fp+fn+pa+na;o=obs[True,True]+obs[True,False];u=obs[False,True]+obs[False,False]
    return dict(known=known,unknownTruth=len(rows)-known,correct=tp+tn,incorrect=fp+fn,abstained=pa+na,tp=tp,tn=tn,fp=fp,fn=fn,
                positives=tp+fn+pa,negatives=tn+fp+na,positiveAbstained=pa,negativeAbstained=na,
                observableTotal=o,observableAccepted=obs[True,False],unobservableTotal=u,unobservableRejected=obs[False,True],
                unobservableAccepted=obs[False,False],coverage=obs[True,False]/o if o else None,unobservableRejectRate=obs[False,True]/u if u else None)

def main():
    selection=read(BASE/'training/run1/selection.json');prefit=read(BASE/'training/run1/pre-fit.json')
    seal=read(BASE/'dataset/seal.json');definitions=read(BASE/'dataset/definitions.json')
    dataset=read(BASE/'dataset/evaluation.json');trainval=read(BASE/'dataset/trainval.json');evaluation=read(BASE/'evaluation/result.json')
    assert definitions['at']<seal['at']<prefit['at']<selection['selectedAt']<evaluation['at']
    assert definitions['protocolSha256']==prefit['protocol']['sha256']
    for item in [prefit['manifest'],prefit['protocol'],prefit['v7Checkpoint'],prefit['v8Checkpoint'],selection['checkpoint'],selection['onnx'],selection['manifest'],seal['trainval'],seal['evaluation'],seal['definitions'],evaluation['selection'],evaluation['dataset']]:verify_record(item)
    for mapping in (prefit['sources'],prefit['dependencies'],seal['reviews']):
        for path,digest in mapping.items():assert sha(ROOT/path)==digest
    all_samples=trainval['samples']+dataset['samples'];assert len(all_samples)==696
    groups={}
    for key in ('sampleId','sha256','decodedRgbSha256'):assert len({s[key] for s in all_samples})==len(all_samples)
    for s in all_samples:
        assert groups.setdefault(s['groupId'],s['split'])==s['split'];assert sha(s['path'])==s['sha256']
        with Image.open(s['path']) as image:
            rgb=image.convert('RGB');payload=f'RGB:{rgb.width}x{rgb.height}:'.encode()+rgb.tobytes()
            assert hashlib.sha256(payload).hexdigest()==s['decodedRgbSha256']
    excluded=read(V8/'dataset/diagnostic.json')['samples']
    assert not {s['sampleId'] for s in all_samples}&{s['sampleId'] for s in excluded}
    by_id={s['sampleId']:s for s in all_samples}
    for b in definitions['boards']:
        review=read(BASE/f"dataset/reviews/{b['boardId']}.json")
        assert review['at']<seal['at'] and review['modelPredictionsSeen'] is False and review['inspectedCells']==16
        assert sha(BASE/f"dataset/boards/{b['boardId']}.png")==review['sourceSha256']
        for cell in b['scenes']:
            r=by_id[f"v9-{b['boardId']}-{cell['index']:02d}"];manual=review['cells'][str(cell['index'])]
            assert r['groupId']==b['groupId'] and r['split']==b['split'] and r['scenario']==cell['scenario']==manual['scenario']
            assert r['labels']==manual['labels'] and r['observable']==manual['observable']
    legacy_source={s['sampleId']:s for s in read(ROOT/'.local/vision-classifiers-v7/dataset/trainval.json')['samples']}
    legacy_reviewed=set()
    for path in (BASE/'dataset/legacy-reviews').glob('*.json'):
        review=read(path);assert review['at']<seal['at'];verify_record(review['sheet'])
        for r in review['rows']:
            original=legacy_source[r['sampleId']];actual=by_id[r['sampleId']]
            assert r['sampleId'] not in legacy_reviewed;legacy_reviewed.add(r['sampleId'])
            assert r['sourceSha256']==original['sha256']==actual['sha256']
            assert original['labels']==actual['labels'] and actual['observable']==r['observable']
    assert len(legacy_reviewed)==144
    features=read(BASE/'training/run1/feature-provenance.json')
    assert len(features['train'])==432 and len(features['validation'])==88 and features['cropApplied'] is False
    for phase in ('train','validation'):
        allowed={s['sampleId'] for s in trainval['samples'] if s['split']==phase}
        assert {r['sampleId'] for r in features[phase]}==allowed
        assert all(r['view']=='full' for r in features[phase])
        assert not allowed&{s['sampleId'] for s in dataset['samples']}
    rows=evaluation['rows'];assert len(rows)==len(dataset['samples'])==392
    t=selection['gateThresholds'];t8=read(V8/'training/run1/selection.json')['gateThresholds']
    for r,s in zip(rows,dataset['samples']):
        assert all(r[k]==v for k,v in s.items());assert decisions(r,t,t8)==r['predictions']
        assert all(r['observableForVariant'][v]==r['observable'] for v in VARIANTS)
    for kind,key in [('cohorts','cohort'),('scenarios','scenario')]:
        for name,d in evaluation[kind].items():
            group=[r for r in rows if r[key]==name and (kind=='cohorts' or r['cohort']=='new-test')]
            assert len(group)==d['photos']
            for v in VARIANTS:
                for a in AXES:assert recount(group,v,a)==d['metrics'][v][a]
    old_path=V8/'evaluation/result.json';old={r['sampleId']:r for r in read(old_path)['rows']}
    mapping={'v7-full':'A-full','v8-roi-gate':'D-trained-roi-gate','v8-roi':'E-trained-roi','v8-full':'F-trained-full'}
    historical=[r for r in rows if r['cohort']!='new-test'];assert len(historical)==len(old)==328
    old_max=0
    for r in historical:
        prior=old[r['sampleId']];assert r['labels']==prior['labels'] and r['sha256']==prior['sha256']
        for view in ('full','roi'):
            assert r[view+'InputSha256']==prior[view+'InputSha256']
            old_max=max(old_max,close(r[view+'Logits'][:15],prior[view+'Logits']))
        for v,ov in mapping.items():assert r['predictions'][v]==prior['predictions'][ov]
    regressions={}
    for c,d in evaluation['cohorts'].items():
        regressions[c]={}
        for v in ('v9-full','v9-full-gate'):
            regressions[c][v]={a:{'correctChange':d['metrics'][v][a]['correct']-d['metrics']['v7-full'][a]['correct'],
                                  'wrongChange':d['metrics'][v][a]['incorrect']-d['metrics']['v7-full'][a]['incorrect'],
                                  'abstained':d['metrics'][v][a]['abstained']} for a in AXES}
    web={};evidence={str(old_path.relative_to(ROOT)):sha(old_path)}
    for provider in ('wasm','webgpu'):
        path=BASE/f'web/results/{provider}.json';data=read(path)
        assert data['provider']==provider and data['experiment']=='v9-full-visibility' and data['warmups']==2
        assert data['modelSha256']==selection['onnx']['sha256'] and data['at']>evaluation['at']
        for file,digest in data['source'].items():assert sha(ROOT/file)==digest
        actual={r['sampleId']:r for r in data['rows']}
        assert len(actual)==len(data['rows'])==392 and set(actual)=={r['sampleId'] for r in rows}
        maximum=0
        for r in rows:
            x=actual[r['sampleId']];assert x['sampleSha256']==r['sha256']
            for view in ('full','roi'):
                assert x[view+'InputSha256']==r[view+'InputSha256'];maximum=max(maximum,close(x[view+'Logits'],r[view+'Logits']))
            assert decisions(x,t,t8)==x['predictions']==r['predictions']
        web[provider]={'photos':392,'imageInferences':784,'decisionsCompared':392*6*5,'decisionDifferences':0,
                       'maxAbsoluteLogitDifference':maximum,'inputHashesMatch':True,'environment':data['environment'],
                       'visibleAtStart':data['visibleAtStart'],'visibleAtEnd':data['visibleAtEnd'],'visibilityEvents':data['visibility']}
        evidence[str(path.relative_to(ROOT))]=sha(path)
    # Check the selected mixture's reported validation counts against exported inference.
    import sys
    sys.path.insert(0,str(Path(__file__).parent))
    import common
    session=common.core.session(selection['onnx']['path']);valid_counts={};original_counts={}
    for s in trainval['samples']:
        if s['split']!='validation':continue
        p=session.run(['logits'],{'images':common.tensor(s)[None].numpy()})[0][0].tolist()
        new=decide(p[15:20]);before=decide(p[:5]);cohort=s['cohort']
        valid_counts.setdefault(cohort,dict.fromkeys(AXES,0));original_counts.setdefault(cohort,dict.fromkeys(AXES,0))
        for a in AXES:
            if s['labels'][a] in ('yes','no'):
                valid_counts[cohort][a]+=new[a]==s['labels'][a];original_counts[cohort][a]+=before[a]==s['labels'][a]
    chosen=next(c for c in selection['candidates'] if c['name']==selection['selectedCandidate'])
    for a in AXES:
        for cohort in valid_counts:
            assert chosen['mix'][a]['counts'][cohort]==valid_counts[cohort][a]
            if cohort!='new-validation':assert valid_counts[cohort][a]>=original_counts[cohort][a]
    for path in (BASE/'training/run1/selection.json',BASE/'evaluation/result.json',BASE/'dataset/seal.json'):evidence[str(path.relative_to(ROOT))]=sha(path)
    result={'at':datetime.now(timezone.utc).isoformat(),'status':'passed','verification':'Parent self-check, not independent reviewer/verifier approval.',
            'modelQualityApproved':False,'samplePhotosVerified':696,'freshPhotosReviewed':128,'legacyObservabilityReviewed':144,
            'noCrossSplitPhotoOrFamilyDuplicates':True,'fitSourcesUnchanged':True,'noTrainingCrop':True,
            'original328PredictionsPreserved':True,'previousOutputMaxAbsoluteDifference':old_max,
            'metricsIndependentlyRecounted':True,'selectedValidationCounts':valid_counts,'regressions':regressions,
            'browser':web,'evidenceSha256':evidence,'scriptSha256':sha(__file__)}
    with (BASE/'evaluation/audit.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2,allow_nan=False)
    print(json.dumps({k:v for k,v in result.items() if k not in ('regressions','evidenceSha256','selectedValidationCounts')},ensure_ascii=False,indent=2))

if __name__=='__main__':main()
