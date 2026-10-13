"""Freeze browser inputs only after a validation-only model selection exists."""
from pathlib import Path
import datetime, hashlib, json, shutil

ROOT=Path(__file__).resolve().parents[3]
LOCAL=ROOT/'.local/vision-classifiers-v2'

def sha(p): return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def record(p):
    p=Path(p).resolve();return {'path':str(p),'bytes':p.stat().st_size,'sha256':sha(p)}
def check(r):
    assert record(r['path'])=={k:r[k] for k in ['path','bytes','sha256']}
def write(p,obj):
    with Path(p).open('x') as f: json.dump(obj,f,ensure_ascii=False,indent=2);f.write('\n')

def main():
    run=LOCAL/'training/run1';seal=json.loads((run/'selection-seal.json').read_text());check(seal['selection'])
    selection=json.loads(Path(seal['selection']['path']).read_text())
    assert selection['heldoutInferencePerformed'] is False and not selection['additionalFineTuningNeeded']
    assert selection['selectedModelId'] and selection['selectionSplit']=='validation'
    for r in selection['sourceRecords']+selection['allCheckpoints']+selection['candidateRecords']:check(r)
    check(selection['protocol']);check(selection['parityCriteria']);check(selection['modelManifest'])
    out=LOCAL/'integration';out.mkdir(exist_ok=True);(out/'models').mkdir(exist_ok=True);(out/'samples').mkdir(exist_ok=True)
    criterion=json.loads((LOCAL/'planning/parity-criteria.json').read_text())
    models=[]
    for m in selection['selected']:
        m=json.loads(json.dumps(m));check(m['onnx']);dest=out/'models'/Path(m['onnx']['path']).name
        assert not dest.exists();shutil.copyfile(m['onnx']['path'],dest);assert sha(dest)==m['onnx']['sha256']
        m['provenanceOnnx']=m['onnx'];m['onnx']=record(dest);m['parity']=criterion;models.append(m)
    baseline_source=ROOT/'.local/vision-classifiers-v1/combined-export/manifest.json'
    baseline=next(m for m in json.loads(baseline_source.read_text())['models'] if m['modelId']=='efficientnet_b0-mlp')
    baseline=json.loads(json.dumps(baseline));check(baseline['onnx']);dest=out/'models'/'v1-efficientnet-b0-mlp.onnx'
    assert not dest.exists();shutil.copyfile(baseline['onnx']['path'],dest);assert sha(dest)==baseline['onnx']['sha256']
    baseline['provenanceOnnx']=baseline['onnx'];baseline['onnx']=record(dest);baseline['parity']=criterion
    baseline['preprocess']['views']=[{'kind':'full'}];baseline['evaluationRole']='frozen-v1-baseline';models.append(baseline)
    data_path=LOCAL/'dataset/evaluation-manifest.json';evseal=json.loads((LOCAL/'dataset/evaluation-seal.json').read_text());assert sha(data_path)==evseal['sha256']
    new=json.loads(data_path.read_text());old_path=ROOT/'.local/vision-classifiers-v1/dataset/manifest.json';old=json.loads(old_path.read_text())
    diagnostic=[dict(s,evaluationRole='diagnostic',originalSplit=s['split']) for s in old['samples'] if s['split'] not in ['train','validation']]
    # Legacy generated evaluation is explicitly distinguished from the new test.
    for s in diagnostic:
        if s['split']=='evaluation':s['split']='external-synthetic'
    samples=[dict(s,evaluationRole='test') for s in new['samples']]+diagnostic
    for s in samples:
        assert sha(s['path'])==s['sha256'];dest=out/'samples'/Path(s['path']).name;assert not dest.exists()
        shutil.copyfile(s['path'],dest);assert sha(dest)==s['sha256'];s['provenancePath']=s['path'];s['path']=str(dest)
    assert len(samples)==60 and len({s['sampleId'] for s in samples})==60 and len({s['sha256'] for s in samples})==60
    now=datetime.datetime.now(datetime.timezone.utc).isoformat()
    write(out/'evaluation-and-diagnostics.json',{'schemaVersion':1,'datasetId':'v2-new32-and-prior28-diagnostic','createdAt':now,'axes':new['axes'],'samples':samples,'evaluationSeal':record(LOCAL/'dataset/evaluation-seal.json'),'referenceLimitations':new['referenceLimitations']+['Prior 28 are repeatedly observed diagnostics, never pooled with new test32.']})
    write(out/'model-manifest.json',{'schemaVersion':1,'frozenAt':now,'selectionSeal':record(run/'selection-seal.json'),'models':models,'baselineSource':record(baseline_source),'parityCriteria':record(LOCAL/'planning/parity-criteria.json')})
    write(out/'preparation.json',{'createdAt':now,'selection':record(run/'final-selection.json'),'selectionSeal':record(run/'selection-seal.json'),'modelManifest':record(out/'model-manifest.json'),'datasetManifest':record(out/'evaluation-and-diagnostics.json'),'evaluationManifest':record(data_path),'oldDatasetManifest':record(old_path),'source':record(__file__),'counts':{'newTest':32,'diagnostic':28,'models':len(models)},'note':'No inference performed by preparation; all selected models and thresholds came from validation only.'})
    print(json.dumps({'models':[m['modelId'] for m in models],'newTest':32,'diagnostic':28,'manifest':record(out/'model-manifest.json')},ensure_ascii=False))

if __name__=='__main__':main()
