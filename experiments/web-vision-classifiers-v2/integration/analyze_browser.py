"""Audit observed browser batches against frozen native references, no inference."""
from pathlib import Path
import collections, datetime, hashlib, json, math

ROOT=Path(__file__).resolve().parents[3]
LOCAL=ROOT/'.local/vision-classifiers-v2'
AXES=['person_visible','head_down','phone_interaction','reading_or_writing']
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def quantile(v,q):
    a=sorted(v);p=(len(a)-1)*q;l=math.floor(p);h=math.ceil(p)
    return a[l]+(a[h]-a[l])*(p-l)
def main():
    plan=json.loads((LOCAL/'integration/browser-plan.json').read_text())
    for k in ['selection','dataset','models']:assert sha(plan[k]['path'])==plan[k]['sha256']
    batches={}
    for p in sorted((LOCAL/'web').glob('*.json')):
        r=json.loads(p.read_text())
        if 'records' not in r or not isinstance(r['records'],list):continue
        if r.get('batchLabel') in batches:raise ValueError('duplicate planned batch')
        batches[r.get('batchLabel')]=(p,r)
    out=[]
    for b in [*plan['cpuSequence'],*plan['gpuSequence']]:
        p,r=batches[b['batchLabel']]
        assert r['modelId']==b['modelId'] and r['sequenceIndex']==b['sequenceIndex']
        assert r['status']=='completed' and r['sourceUnchanged']
        rows=r['records'];assert len(rows)==180 and len({x['sampleId'] for x in rows})==60
        assert all(x['runStatus']=='ok' for x in rows)
        assert all(n==3 for n in collections.Counter(x['sampleId'] for x in rows).values())
        refpath=LOCAL/('integration/baseline/result.json' if r['modelId']=='efficientnet_b0-mlp' else f"training/evaluation60/reference/{r['modelId']}.json")
        refs={x['sampleId']:x for x in json.loads(refpath.read_text())['rows']}
        mismatches=[];maxerr=0.0
        for x in rows:
            ref=refs[x['sampleId']]
            if x['inputSha256']!=ref['inputSha256']:mismatches.append([x['sampleId'],'inputSha'])
            if x['observations']!=ref['predictions']:mismatches.append([x['sampleId'],'decision'])
            if x['labels']!=ref['groundTruth']:mismatches.append([x['sampleId'],'groundTruth'])
            for axis,value in zip(AXES,x['logits']):
                assert math.isfinite(value)
                error=abs(value-ref['logits'][axis]);maxerr=max(maxerr,error)
                if error>.001+.001*abs(ref['logits'][axis]):mismatches.append([x['sampleId'],axis,'tolerance',error])
        timings={key:{'p50':quantile([x['timings'][key] for x in rows],.5),'p95':quantile([x['timings'][key] for x in rows],.95)} for key in ['preprocessMs','inferenceMs','endToEndMs']}
        first={x['sampleId']:x for x in rows if x['repetition']==1}
        metrics={}
        for split in ['evaluation','external-human','external-synthetic']:
            selected=[x for x in first.values() if x['split']==split];metrics[split]={}
            for axis in AXES:
                cm=dict.fromkeys(['tp','tn','fp','fn','unknown'],0)
                for x in selected:
                    gt=x['labels'][axis];pred=x['observations'][axis]
                    key='unknown' if gt=='unknown' else 'tp' if gt==pred=='yes' else 'tn' if gt==pred=='no' else 'fp' if pred=='yes' else 'fn'
                    cm[key]+=1
                cm.update(correct=cm['tp']+cm['tn'],known=len(selected)-cm['unknown'],allPredictedNo=all(x['observations'][axis]=='no' for x in selected))
                metrics[split][axis]=cm
        out.append({'batchLabel':b['batchLabel'],'sequenceIndex':b['sequenceIndex'],'modelId':r['modelId'],'provider':r['provider'],'raw':{'path':str(p),'sha256':sha(p)},'reference':{'path':str(refpath),'sha256':sha(refpath)},'status':r['status'],'rows':len(rows),'uniquePhotos':len(first),'nativeParity':{'passed':not mismatches,'mismatches':mismatches,'maxAbsLogitError':maxerr},'allVisible':all(x['visibleThroughout'] for x in rows),'sourceUnchanged':r['sourceUnchanged'],'environment':r['environment'],'runtimeFileBytes':r['actualRuntimeFileBytes'],'timingsMs':timings,'memory':[{ 'stage':x['stage'],'status':x['userAgentSpecificMemory']['status'],'bytes':x['userAgentSpecificMemory'].get('bytes')} for x in r['memory']],'qualityUnique':metrics})
    result={'createdAt':datetime.datetime.now(datetime.timezone.utc).isoformat(),'status':'pass' if all(x['nativeParity']['passed'] and x['allVisible'] for x in out) else 'needs-review','sourceSha256':sha(__file__),'planSha256':sha(LOCAL/'integration/browser-plan.json'),'batches':out,'timedRows':sum(x['rows'] for x in out),'uniquePhotosAcrossAllBatches':60,'notes':['32 new synthetic test + 28 prior diagnostics; repetitions are not new evidence.','Memory values are browser page+associated-worker estimates, not model RAM/OS peak/GPU VRAM.','Desktop Chrome evidence only; no physical student tablet test.']}
    dest=LOCAL/'integration/browser-analysis.json'
    with dest.open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2);f.write('\n')
    print(json.dumps({'status':result['status'],'path':str(dest),'sha256':sha(dest),'batches':[{k:x[k] for k in ['batchLabel','provider','nativeParity','timingsMs','memory']} for x in out]},ensure_ascii=False,indent=2))
if __name__=='__main__':main()
